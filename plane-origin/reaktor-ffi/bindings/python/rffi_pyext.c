#define PY_SSIZE_T_CLEAN
#include <Python.h>
#include <reaktor/ffi/RffiAbi.h>
#include <stdint.h>

/*
 * Zero-copy CPython C-API extension for reaktor-ffi:
 *   - Uses METH_FASTCALL (zero tuple/dict argument allocation)
 *   - Uses Py_buffer (PyBUF_SIMPLE / PyBUF_WRITABLE) for zero-copy access to bytearray/memoryview/mmap
 *   - Exposes Tier-1 call_sync_len, batch_call, and Tier-2 shm_call
 */

static PyObject* py_runtime_create(PyObject* self, PyObject* const* args, Py_ssize_t nargs) {
    (void)self; (void)args; (void)nargs;
    uint64_t h = rffi_runtime_create();
    if (h != 0) rffi_register_builtin_ops(h);
    return PyLong_FromUnsignedLongLong(h);
}

static PyObject* py_runtime_close(PyObject* self, PyObject* const* args, Py_ssize_t nargs) {
    (void)self;
    if (nargs != 1) { PyErr_SetString(PyExc_TypeError, "expected 1 arg"); return NULL; }
    uint64_t h = PyLong_AsUnsignedLongLong(args[0]);
    uint32_t st = rffi_runtime_close(h);
    return PyLong_FromUnsignedLong(st);
}

static PyObject* py_call_sync(PyObject* self, PyObject* const* args, Py_ssize_t nargs) {
    (void)self;
    if (nargs != 4) {
        PyErr_SetString(PyExc_TypeError, "call_sync(handle, op_id, req_buf, resp_buf)");
        return NULL;
    }
    uint64_t handle = PyLong_AsUnsignedLongLong(args[0]);
    uint32_t op_id = (uint32_t)PyLong_AsUnsignedLong(args[1]);
    Py_buffer req_view, resp_view;
    if (PyObject_GetBuffer(args[2], &req_view, PyBUF_SIMPLE) < 0) return NULL;
    if (PyObject_GetBuffer(args[3], &resp_view, PyBUF_WRITABLE) < 0) {
        PyBuffer_Release(&req_view);
        return NULL;
    }
    int32_t n = rffi_call_sync_len(
        handle, op_id,
        (const uint8_t*)req_view.buf, (uint32_t)req_view.len,
        (uint8_t*)resp_view.buf, (uint32_t)resp_view.len
    );
    PyBuffer_Release(&resp_view);
    PyBuffer_Release(&req_view);
    return PyLong_FromLong(n);
}

static PyObject* py_batch_call_uniform(PyObject* self, PyObject* const* args, Py_ssize_t nargs) {
    (void)self;
    if (nargs != 6) {
        PyErr_SetString(PyExc_TypeError, "batch_call_uniform(handle, op_id, count, stride, req_slab, resp_slab)");
        return NULL;
    }
    uint64_t handle = PyLong_AsUnsignedLongLong(args[0]);
    uint32_t op_id = (uint32_t)PyLong_AsUnsignedLong(args[1]);
    uint32_t count = (uint32_t)PyLong_AsUnsignedLong(args[2]);
    uint32_t stride = (uint32_t)PyLong_AsUnsignedLong(args[3]);
    Py_buffer req_view, resp_view;
    if (PyObject_GetBuffer(args[4], &req_view, PyBUF_SIMPLE) < 0) return NULL;
    if (PyObject_GetBuffer(args[5], &resp_view, PyBUF_WRITABLE) < 0) {
        PyBuffer_Release(&req_view);
        return NULL;
    }
    rffi_batch_item_t stack_items[128];
    rffi_batch_item_t* items = (count <= 128) ? stack_items : (rffi_batch_item_t*)malloc(count * sizeof(rffi_batch_item_t));
    for (uint32_t i = 0; i < count; ++i) {
        items[i].op_id = op_id;
        items[i].req_off = i * stride;
        items[i].req_len = stride;
        items[i].resp_off = 0;
        items[i].resp_len = 0;
        items[i].status = 0;
    }
    uint32_t rc = rffi_batch_call(
        handle, items, count,
        (const uint8_t*)req_view.buf, (uint32_t)req_view.len,
        (uint8_t*)resp_view.buf, (uint32_t)resp_view.len
    );
    if (items != stack_items) free(items);
    PyBuffer_Release(&resp_view);
    PyBuffer_Release(&req_view);
    return PyLong_FromUnsignedLong(rc);
}

static PyMethodDef RffiMethods[] = {
    {"runtime_create", (PyCFunction)py_runtime_create, METH_FASTCALL, "Create RFFI runtime with builtin ops"},
    {"runtime_close",  (PyCFunction)py_runtime_close,  METH_FASTCALL, "Close RFFI runtime"},
    {"call_sync",      (PyCFunction)py_call_sync,      METH_FASTCALL, "Zero-copy Py_buffer Tier-1 sync call"},
    {"batch_call_uniform", (PyCFunction)py_batch_call_uniform, METH_FASTCALL, "Zero-copy batched Tier-1 call"},
    {NULL, NULL, 0, NULL}
};

static struct PyModuleDef rffimodule = {
    PyModuleDef_HEAD_INIT,
    "rffi_pyext",
    "Zero-copy reaktor-ffi CPython extension",
    -1,
    RffiMethods
};

PyMODINIT_FUNC PyInit_rffi_pyext(void) {
    return PyModule_Create(&rffimodule);
}
