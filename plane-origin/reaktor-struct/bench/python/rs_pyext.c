#define PY_SSIZE_T_CLEAN
#include <Python.h>
#include <math.h>
#include <stdint.h>
#include <string.h>

#define RS_ARRAY_HDR 64
#define RS_ROWS_OFF 72
#define RS_ROW_STRIDE 72
#define O_ID 0
#define O_SCORE 8
#define O_BALANCE 16
#define O_AGE 24
#define O_LEVEL 28
#define O_ACTIVE 32
#define O_NAME 40
#define O_EMAIL 56

static inline uint32_t load_u32(const uint8_t* p) { uint32_t v; memcpy(&v, p, 4); return v; }
static inline int32_t load_i32(const uint8_t* p) { int32_t v; memcpy(&v, p, 4); return v; }
static inline uint64_t load_u64(const uint8_t* p) { uint64_t v; memcpy(&v, p, 8); return v; }
static inline int64_t load_i64(const uint8_t* p) { int64_t v; memcpy(&v, p, 8); return v; }
static inline double load_f64(const uint8_t* p) { double v; memcpy(&v, p, 8); return v; }
static inline void store_i32(uint8_t* p, int32_t v) { memcpy(p, &v, 4); }
static inline void store_f64(uint8_t* p, double v) { memcpy(p, &v, 8); }

static inline uint64_t id_mix(int64_t id) {
    uint64_t u = (uint64_t)id;
    return ((u & 0xFFFFFFFFull) ^ (u >> 32)) & 0xFFFFull;
}

static uint64_t verify_impl(const uint8_t* base, size_t total_bytes) {
    if (total_bytes < RS_ROWS_OFF) return 1;
    if (memcmp(base, "RKSTRUCT", 8) != 0) return 1;
    if (load_u64(base + 16) != total_bytes) return 1;
    uint32_t n = load_u32(base + RS_ARRAY_HDR);
    size_t rows_end = RS_ROWS_OFF + (size_t)n * RS_ROW_STRIDE;
    if (rows_end > total_bytes) return 1;
    uint64_t heap_lo = (rows_end + 7u) & ~((size_t)7u);
    uint64_t bad = 0;
    const uint8_t* p = base + RS_ROWS_OFF;
    for (uint32_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        bad |= (p[O_ACTIVE] > 1u);
        bad |= ((load_u64(p + O_ACTIVE) >> 8) != 0ull);
        uint32_t nl = load_u32(p + O_NAME);
        if (nl > 12u) {
            uint64_t at = (uint64_t)load_u32(p + O_NAME + 12) << 3;
            if ((at < heap_lo) | (at > total_bytes) | ((uint64_t)nl > total_bytes - at)) bad = 1;
            else if (load_u64(p + O_NAME + 4) != load_u64(base + at)) bad = 1;
        }
        uint32_t el = load_u32(p + O_EMAIL);
        if (el > 12u) {
            uint64_t at = (uint64_t)load_u32(p + O_EMAIL + 12) << 3;
            if ((at < heap_lo) | (at > total_bytes) | ((uint64_t)el > total_bytes - at)) bad = 1;
            else if (load_u64(p + O_EMAIL + 4) != load_u64(base + at)) bad = 1;
        }
    }
    return bad;
}

static PyObject* py_scan(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t n;
    if (!PyArg_ParseTuple(args, "y*n", &view, &n)) return NULL;
    const uint8_t* p = (const uint8_t*)view.buf + RS_ROWS_OFF;
    double s = 0.0;
    for (Py_ssize_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        s += load_f64(p + O_SCORE) + load_i32(p + O_AGE);
    }
    PyBuffer_Release(&view);
    return PyLong_FromLongLong(llround(s * 1000.0));
}

static PyObject* py_filter(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t n;
    if (!PyArg_ParseTuple(args, "y*n", &view, &n)) return NULL;
    const uint8_t* p = (const uint8_t*)view.buf + RS_ROWS_OFF;
    uint64_t c = 0;
    for (Py_ssize_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        c += (p[O_ACTIVE] != 0) & (load_i32(p + O_LEVEL) > 5);
    }
    PyBuffer_Release(&view);
    return PyLong_FromUnsignedLongLong(c);
}

static PyObject* py_random(PyObject* self, PyObject* args) {
    Py_buffer view, perm_view;
    Py_ssize_t n;
    if (!PyArg_ParseTuple(args, "y*y*n", &view, &perm_view, &n)) return NULL;
    const uint8_t* base = (const uint8_t*)view.buf;
    const uint8_t* first = base + RS_ROWS_OFF;
    const uint32_t* perm = (const uint32_t*)perm_view.buf;
    uint64_t c = 0;
    for (Py_ssize_t i = 0; i < n; i++) {
        const uint8_t* p = first + (size_t)perm[i] * RS_ROW_STRIDE;
        int64_t id = load_i64(p + O_ID);
        uint32_t nl = load_u32(p + O_NAME);
        uint32_t el = load_u32(p + O_EMAIL);
        uint8_t e0 = el <= 12u ? p[O_EMAIL + 4] : base[(size_t)load_u32(p + O_EMAIL + 12) << 3];
        c += id_mix(id) + nl + e0;
    }
    PyBuffer_Release(&view);
    PyBuffer_Release(&perm_view);
    return PyLong_FromUnsignedLongLong(c);
}

static PyObject* py_name_eq(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t n;
    unsigned long long k0, k1;
    if (!PyArg_ParseTuple(args, "y*nKK", &view, &n, &k0, &k1)) return NULL;
    const uint8_t* p = (const uint8_t*)view.buf + RS_ROWS_OFF;
    uint64_t c = 0;
    for (Py_ssize_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        c += (load_u64(p + O_NAME) == k0) & (load_u64(p + O_NAME + 8) == k1);
    }
    PyBuffer_Release(&view);
    return PyLong_FromUnsignedLongLong(c);
}

static PyObject* py_verify(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t total_bytes;
    if (!PyArg_ParseTuple(args, "y*n", &view, &total_bytes)) return NULL;
    uint64_t bad = verify_impl((const uint8_t*)view.buf, (size_t)total_bytes);
    PyBuffer_Release(&view);
    return PyLong_FromUnsignedLongLong(bad);
}

static PyObject* py_wire_scan(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t total_bytes;
    if (!PyArg_ParseTuple(args, "y*n", &view, &total_bytes)) return NULL;
    const uint8_t* base = (const uint8_t*)view.buf;
    if (verify_impl(base, (size_t)total_bytes) != 0) {
        PyBuffer_Release(&view);
        return PyLong_FromLong(0);
    }
    uint32_t n = load_u32(base + RS_ARRAY_HDR);
    const uint8_t* p = base + RS_ROWS_OFF;
    double s = 0.0;
    for (uint32_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        s += load_f64(p + O_SCORE) + load_i32(p + O_AGE);
    }
    PyBuffer_Release(&view);
    return PyLong_FromLongLong(llround(s * 1000.0));
}

static inline void store_u32(uint8_t* p, uint32_t v) { memcpy(p, &v, 4); }
static inline void store_u64(uint8_t* p, uint64_t v) { memcpy(p, &v, 8); }
static inline void store_i64(uint8_t* p, int64_t v) { memcpy(p, &v, 8); }

static PyObject *k_id, *k_score, *k_balance, *k_age, *k_level, *k_active, *k_name, *k_email;

static inline void write_str16(uint8_t* base, uint8_t* slot, size_t* cur, const char* s, Py_ssize_t len) {
    uint32_t l = (uint32_t)len;
    if (l <= 12u) {
        memset(slot, 0, 16);
        store_u32(slot, l);
        if (l) memcpy(slot + 4, s, l);
    } else {
        size_t at = *cur;
        size_t al = ((size_t)l + 7u) & ~((size_t)7u);
        store_u32(slot, l);
        memcpy(slot + 4, s, 8);
        store_u32(slot + 12, (uint32_t)(at >> 3));
        memcpy(base + at, s, l);
        if (al > l) memset(base + at + l, 0, al - l);
        *cur = at + al;
    }
}

static PyObject* py_build(PyObject* self, PyObject* args) {
    Py_buffer view;
    PyObject* src;
    if (!PyArg_ParseTuple(args, "w*O", &view, &src)) return NULL;
    Py_ssize_t n = PyList_GET_SIZE(src);
    uint8_t* base = (uint8_t*)view.buf;
    memset(base, 0, RS_ROWS_OFF);
    memcpy(base, "RKSTRUCT", 8);
    store_u32(base + 24, 5u);
    store_u32(base + 28, 1u);
    store_u32(base + 32, RS_ROWS_OFF >> 3);
    store_u32(base + 40, 1u);
    store_u32(base + RS_ARRAY_HDR, (uint32_t)n);
    store_u32(base + RS_ARRAY_HDR + 4, (uint32_t)n);

    size_t cur = ((size_t)RS_ROWS_OFF + (size_t)n * RS_ROW_STRIDE + 7u) & ~((size_t)7u);
    uint8_t* p = base + RS_ROWS_OFF;
    for (Py_ssize_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        PyObject* item = PyList_GET_ITEM(src, i);
        PyObject* o_id = PyObject_GetAttr(item, k_id);
        PyObject* o_score = PyObject_GetAttr(item, k_score);
        PyObject* o_balance = PyObject_GetAttr(item, k_balance);
        PyObject* o_age = PyObject_GetAttr(item, k_age);
        PyObject* o_level = PyObject_GetAttr(item, k_level);
        PyObject* o_active = PyObject_GetAttr(item, k_active);
        PyObject* o_name = PyObject_GetAttr(item, k_name);
        PyObject* o_email = PyObject_GetAttr(item, k_email);

        store_i64(p + O_ID, PyLong_AsLongLong(o_id));
        store_f64(p + O_SCORE, PyFloat_AsDouble(o_score));
        store_f64(p + O_BALANCE, PyFloat_AsDouble(o_balance));
        store_i32(p + O_AGE, (int32_t)PyLong_AsLong(o_age));
        store_i32(p + O_LEVEL, (int32_t)PyLong_AsLong(o_level));
        store_u64(p + O_ACTIVE, PyObject_IsTrue(o_active) ? 1ull : 0ull);

        Py_ssize_t nl = 0, el = 0;
        const char* ns = PyUnicode_AsUTF8AndSize(o_name, &nl);
        const char* es = PyUnicode_AsUTF8AndSize(o_email, &el);
        write_str16(base, p + O_NAME, &cur, ns, nl);
        write_str16(base, p + O_EMAIL, &cur, es, el);

        Py_DECREF(o_id); Py_DECREF(o_score); Py_DECREF(o_balance);
        Py_DECREF(o_age); Py_DECREF(o_level); Py_DECREF(o_active);
        Py_DECREF(o_name); Py_DECREF(o_email);
    }
    store_u64(base + 16, (uint64_t)cur);
    PyBuffer_Release(&view);
    return PyLong_FromSize_t(cur);
}

static PyObject* py_update(PyObject* self, PyObject* args) {
    Py_buffer view;
    Py_ssize_t n;
    if (!PyArg_ParseTuple(args, "w*n", &view, &n)) return NULL;
    uint8_t* p = (uint8_t*)view.buf + RS_ROWS_OFF;
    for (Py_ssize_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        store_i32(p + O_AGE, load_i32(p + O_AGE) + 1);
        store_f64(p + O_SCORE, load_f64(p + O_SCORE) + 0.5);
    }
    PyBuffer_Release(&view);
    return PyLong_FromSsize_t(n);
}

static PyMethodDef RsMethods[] = {
    {"scan", py_scan, METH_VARARGS, "Zero-copy scan"},
    {"filter", py_filter, METH_VARARGS, "Zero-copy filter"},
    {"random", py_random, METH_VARARGS, "Zero-copy random"},
    {"name_eq", py_name_eq, METH_VARARGS, "Zero-copy name_eq"},
    {"verify", py_verify, METH_VARARGS, "Zero-copy verify"},
    {"wire_scan", py_wire_scan, METH_VARARGS, "Zero-copy verify+scan"},
    {"build", py_build, METH_VARARGS, "Zero-copy build from Python objects"},
    {"update", py_update, METH_VARARGS, "Zero-copy in-place update"},
    {NULL, NULL, 0, NULL}
};

static struct PyModuleDef rsmodule = {
    PyModuleDef_HEAD_INIT, "rs_pyext", NULL, -1, RsMethods
};

PyMODINIT_FUNC PyInit_rs_pyext(void) {
    k_id = PyUnicode_InternFromString("id");
    k_score = PyUnicode_InternFromString("score");
    k_balance = PyUnicode_InternFromString("balance");
    k_age = PyUnicode_InternFromString("age");
    k_level = PyUnicode_InternFromString("level");
    k_active = PyUnicode_InternFromString("active");
    k_name = PyUnicode_InternFromString("name");
    k_email = PyUnicode_InternFromString("email");
    return PyModule_Create(&rsmodule);
}
