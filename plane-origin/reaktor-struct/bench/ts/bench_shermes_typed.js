"use strict";

// Static Hermes (-typed -O) benchmark:
// Compares reaktor-struct (c_ptr direct native binding) vs raw-ts (typed class)
// vs flatbuffers (typed binary reader) vs json vs protobuf (typed wire codec).

(function () {
  const _now_ns = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_now_ns(): c_double { throw 0; });
  const _alloc = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_alloc(bytes: c_int): c_ptr { throw 0; });
  const _free = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_free(p: c_ptr): void {});
  const _zero = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_zero(p: c_ptr, off: c_int, len: c_int): void {});
  const _load_f64 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_load_f64(p: c_ptr, off: c_int): c_double { throw 0; });
  const _load_i32 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_load_i32(p: c_ptr, off: c_int): c_int { throw 0; });
  const _load_u32 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_load_u32(p: c_ptr, off: c_int): c_uint { throw 0; });
  const _load_u8 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_load_u8(p: c_ptr, off: c_int): c_int { throw 0; });
  const _store_f64 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_store_f64(p: c_ptr, off: c_int, v: c_double): void {});
  const _store_i32 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_store_i32(p: c_ptr, off: c_int, v: c_int): void {});
  const _store_u32 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_store_u32(p: c_ptr, off: c_int, v: c_uint): void {});
  const _store_u8 = $SHBuiltin.extern_c({ include: "rs_shermes.h" }, function rs_store_u8(p: c_ptr, off: c_int, v: c_int): void {});

  class Person {
    id: number;
    score: number;
    balance: number;
    age: number;
    level: number;
    active: boolean;
    name: string;
    email: string;
    constructor(
      id: number,
      score: number,
      balance: number,
      age: number,
      level: number,
      active: boolean,
      name: string,
      email: string
    ) {
      this.id = id;
      this.score = score;
      this.balance = balance;
      this.age = age;
      this.level = level;
      this.active = active;
      this.name = name;
      this.email = email;
    }
  }

  const FIRST_NAMES: Array<string> = [
    "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
    "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya"
  ];

  let rngState: number = 42;
  function rngNext(): number {
    let x: number = rngState >>> 0;
    x = (x ^ (x << 13)) >>> 0;
    x = (x ^ (x >>> 17)) >>> 0;
    x = (x ^ (x << 5)) >>> 0;
    rngState = x;
    return x;
  }

  function makePeople(n: number): Array<Person> {
    rngState = 42;
    const out: Array<Person> = [];
    for (let i = 0; i < n; i++) {
      const r1 = rngNext();
      const r2 = rngNext();
      const r3 = rngNext();
      const r4 = rngNext();
      const id = 1000000000000 + i * 7919;
      const score = (r1 % 100000) / 1000.0;
      const balance = (r2 % 10000000) / 100.0;
      const age = 18 + (r3 % 63);
      const level = (r3 >>> 8) % 10;
      const active = ((r3 >>> 16) % 10) < 7;
      const first = FIRST_NAMES[r4 & 15];
      let name = first;
      if (((r4 >>> 4) & 3) !== 0) {
        name = first + " " + String.fromCharCode(65 + ((r4 >>> 6) % 26));
      }
      const lower = String.fromCharCode(first.charCodeAt(0) + 32) + first.slice(1);
      const email = lower + String((r4 >>> 12) % 100000) + "@example.com";
      out.push(new Person(id, score, balance, age, level, active, name, email));
    }
    return out;
  }

  function makePerm(n: number): Array<number> {
    const perm: Array<number> = [];
    for (let i = 0; i < n; i++) perm.push(i);
    rngState = 7;
    for (let i = n; i > 1; i--) {
      const j = rngNext() % i;
      const t = perm[i - 1];
      perm[i - 1] = perm[j];
      perm[j] = t;
    }
    return perm;
  }

  function idMixNum(id: number): number {
    const lo = id >>> 0;
    const hi = Math.floor(id / 4294967296) >>> 0;
    return (lo ^ hi) & 0xffff;
  }

  function scoreCheck(s: number): number {
    return Math.round(s * 1000.0);
  }

  // ---- reaktor-struct Rev 3 builder over c_ptr
  const RS_ROWS_OFF = 72;
  const RS_ROW_STRIDE = 72;

  function rsBuild(base: c_ptr, src: Array<Person>): number {
    "use unsafe";
    const n = src.length;
    _zero(base, 0, RS_ROWS_OFF);
    _store_u8(base, 0, 82); _store_u8(base, 1, 75); _store_u8(base, 2, 83); _store_u8(base, 3, 84);
    _store_u8(base, 4, 82); _store_u8(base, 5, 85); _store_u8(base, 6, 67); _store_u8(base, 7, 84);
    _store_u32(base, 24, 5);
    _store_u32(base, 28, 1);
    _store_u32(base, 32, RS_ROWS_OFF >>> 3);
    _store_u32(base, 40, 1);
    _store_u32(base, 64, n);
    _store_u32(base, 68, n);

    let cur = (RS_ROWS_OFF + n * RS_ROW_STRIDE + 7) & ~7;
    let off = RS_ROWS_OFF;
    for (let i = 0; i < n; i++, off += RS_ROW_STRIDE) {
      const p = src[i];
      const id = p.id;
      _store_u32(base, off, id >>> 0);
      _store_u32(base, off + 4, Math.floor(id / 4294967296) >>> 0);
      _store_f64(base, off + 8, p.score);
      _store_f64(base, off + 16, p.balance);
      _store_i32(base, off + 24, p.age);
      _store_i32(base, off + 28, p.level);
      _store_u32(base, off + 32, p.active ? 1 : 0);
      _store_u32(base, off + 36, 0);

      const nm = p.name;
      const nlen = nm.length;
      if (nlen <= 12) {
        _store_u32(base, off + 40, nlen);
        _store_u32(base, off + 44, 0);
        _store_u32(base, off + 48, 0);
        _store_u32(base, off + 52, 0);
        for (let k = 0; k < nlen; k++) _store_u8(base, off + 44 + k, nm.charCodeAt(k));
      } else {
        const alen = (nlen + 7) & ~7;
        _store_u32(base, off + 40, nlen);
        for (let k = 0; k < 8; k++) _store_u8(base, off + 44 + k, nm.charCodeAt(k));
        _store_u32(base, off + 52, cur >>> 3);
        for (let k = 0; k < nlen; k++) _store_u8(base, cur + k, nm.charCodeAt(k));
        for (let k = nlen; k < alen; k++) _store_u8(base, cur + k, 0);
        cur += alen;
      }

      const em = p.email;
      const elen = em.length;
      if (elen <= 12) {
        _store_u32(base, off + 56, elen);
        _store_u32(base, off + 60, 0);
        _store_u32(base, off + 64, 0);
        _store_u32(base, off + 68, 0);
        for (let k = 0; k < elen; k++) _store_u8(base, off + 60 + k, em.charCodeAt(k));
      } else {
        const alen = (elen + 7) & ~7;
        _store_u32(base, off + 56, elen);
        for (let k = 0; k < 8; k++) _store_u8(base, off + 60 + k, em.charCodeAt(k));
        _store_u32(base, off + 68, cur >>> 3);
        for (let k = 0; k < elen; k++) _store_u8(base, cur + k, em.charCodeAt(k));
        for (let k = elen; k < alen; k++) _store_u8(base, cur + k, 0);
        cur += alen;
      }
    }
    _store_u32(base, 16, cur >>> 0);
    _store_u32(base, 20, 0);
    return cur;
  }

  function rsVerify(base: c_ptr, totalBytes: number): number {
    "use unsafe";
    if (totalBytes < RS_ROWS_OFF) return 1;
    if (_load_u8(base, 0) !== 82 || _load_u8(base, 1) !== 75) return 1;
    const n = _load_u32(base, 64);
    const rowsEnd = RS_ROWS_OFF + n * RS_ROW_STRIDE;
    if (rowsEnd > totalBytes) return 1;
    const heapLo = (rowsEnd + 7) & ~7;
    let bad = 0;
    for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
      if ((_load_u32(base, off + 32) >>> 1) !== 0 || _load_u32(base, off + 36) !== 0) bad = 1;
      const nlen = _load_u32(base, off + 40);
      if (nlen > 12) {
        const at = _load_u32(base, off + 52) * 8;
        if (at < heapLo || at + nlen > totalBytes) bad = 1;
        else if (_load_u32(base, off + 44) !== _load_u32(base, at) || _load_u32(base, off + 48) !== _load_u32(base, at + 4)) bad = 1;
      }
      const elen = _load_u32(base, off + 56);
      if (elen > 12) {
        const at = _load_u32(base, off + 68) * 8;
        if (at < heapLo || at + elen > totalBytes) bad = 1;
        else if (_load_u32(base, off + 60) !== _load_u32(base, at) || _load_u32(base, off + 64) !== _load_u32(base, at + 4)) bad = 1;
      }
    }
    return bad;
  }

  // ---- Typed Proto3 encoder/decoder over c_ptr (exact wire match vs protoc 36.2)
  function varintSizeU32(v: number): number {
    const u = v >>> 0;
    if (u < 0x80) return 1;
    if (u < 0x4000) return 2;
    if (u < 0x200000) return 3;
    if (u < 0x10000000) return 4;
    return 5;
  }
  function varintSizeU53(v: number): number {
    let n = 1;
    let x = v;
    while (x >= 128) { x = Math.floor(x / 128); n++; }
    return n;
  }
  function writeVarintU32(p: c_ptr, pos: number, v: number): number {
    "use unsafe";
    let u = v >>> 0;
    while (u >= 0x80) {
      _store_u8(p, pos++, (u & 0x7f) | 0x80);
      u >>>= 7;
    }
    _store_u8(p, pos++, u);
    return pos;
  }
  function writeVarintU53(p: c_ptr, pos: number, v: number): number {
    "use unsafe";
    let lo = v >>> 0;
    let hi = Math.floor(v / 4294967296) >>> 0;
    while (hi > 0 || lo >= 0x80) {
      _store_u8(p, pos++, (lo & 0x7f) | 0x80);
      lo = ((lo >>> 7) | (hi << 25)) >>> 0;
      hi >>>= 7;
    }
    _store_u8(p, pos++, lo);
    return pos;
  }
  function pbEncode(out: c_ptr, src: Array<Person>): number {
    "use unsafe";
    const n = src.length;
    let pos = 0;
    for (let i = 0; i < n; i++) {
      const p = src[i];
      let sz = 0;
      if (p.id !== 0) sz += 1 + varintSizeU53(p.id);
      if (p.score !== 0) sz += 9;
      if (p.balance !== 0) sz += 9;
      if (p.age !== 0) sz += 1 + varintSizeU32(p.age);
      if (p.level !== 0) sz += 1 + varintSizeU32(p.level);
      if (p.active) sz += 2;
      const nl = p.name.length;
      if (nl > 0) sz += 1 + varintSizeU32(nl) + nl;
      const el = p.email.length;
      if (el > 0) sz += 1 + varintSizeU32(el) + el;

      _store_u8(out, pos++, 0x0a);
      pos = writeVarintU32(out, pos, sz);
      if (p.id !== 0) { _store_u8(out, pos++, 0x08); pos = writeVarintU53(out, pos, p.id); }
      if (p.score !== 0) { _store_u8(out, pos++, 0x11); _store_f64(out, pos, p.score); pos += 8; }
      if (p.balance !== 0) { _store_u8(out, pos++, 0x19); _store_f64(out, pos, p.balance); pos += 8; }
      if (p.age !== 0) { _store_u8(out, pos++, 0x20); pos = writeVarintU32(out, pos, p.age); }
      if (p.level !== 0) { _store_u8(out, pos++, 0x28); pos = writeVarintU32(out, pos, p.level); }
      if (p.active) { _store_u8(out, pos++, 0x30); _store_u8(out, pos++, 1); }
      if (nl > 0) {
        _store_u8(out, pos++, 0x3a);
        pos = writeVarintU32(out, pos, nl);
        for (let k = 0; k < nl; k++) _store_u8(out, pos++, p.name.charCodeAt(k));
      }
      if (el > 0) {
        _store_u8(out, pos++, 0x42);
        pos = writeVarintU32(out, pos, el);
        for (let k = 0; k < el; k++) _store_u8(out, pos++, p.email.charCodeAt(k));
      }
    }
    return pos;
  }

  function pbDecode(buf: c_ptr, len: number): Array<Person> {
    "use unsafe";
    let pos = 0;
    const res: Array<Person> = [];
    while (pos < len) {
      const tag = _load_u8(buf, pos++);
      if (tag !== 0x0a) break;
      let msgLen = 0;
      let shift = 0;
      for (;;) {
        const b = _load_u8(buf, pos++);
        msgLen |= (b & 0x7f) << shift;
        if ((b & 0x80) === 0) break;
        shift += 7;
      }
      const end = pos + msgLen;
      let id = 0, score = 0, balance = 0, age = 0, level = 0;
      let active = false;
      let name = "", email = "";
      while (pos < end) {
        const ft = _load_u8(buf, pos++);
        if (ft === 0x08) {
          let lo = 0, hi = 0;
          let b = _load_u8(buf, pos++); lo = b & 0x7f;
          if (b >= 128) { b = _load_u8(buf, pos++); lo |= (b & 0x7f) << 7;
          if (b >= 128) { b = _load_u8(buf, pos++); lo |= (b & 0x7f) << 14;
          if (b >= 128) { b = _load_u8(buf, pos++); lo |= (b & 0x7f) << 21;
          if (b >= 128) { b = _load_u8(buf, pos++); lo |= (b & 0x0f) << 28; hi = (b & 0x70) >>> 4;
          if (b >= 128) { b = _load_u8(buf, pos++); hi |= (b & 0x7f) << 3;
          if (b >= 128) { b = _load_u8(buf, pos++); hi |= (b & 0x7f) << 10;
          if (b >= 128) { b = _load_u8(buf, pos++); hi |= (b & 0x7f) << 17;
          if (b >= 128) { b = _load_u8(buf, pos++); hi |= (b & 0x7f) << 24;
          if (b >= 128) { pos++; } } } } } } } } }
          id = (hi >>> 0) * 4294967296 + (lo >>> 0);
        } else if (ft === 0x11) {
          score = _load_f64(buf, pos); pos += 8;
        } else if (ft === 0x19) {
          balance = _load_f64(buf, pos); pos += 8;
        } else if (ft === 0x20) {
          let v = 0, sh = 0;
          for (;;) { const b = _load_u8(buf, pos++); v |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          age = v | 0;
        } else if (ft === 0x28) {
          let v = 0, sh = 0;
          for (;;) { const b = _load_u8(buf, pos++); v |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          level = v | 0;
        } else if (ft === 0x30) {
          active = _load_u8(buf, pos++) !== 0;
        } else if (ft === 0x3a) {
          let sl = 0, sh = 0;
          for (;;) { const b = _load_u8(buf, pos++); sl |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          let s = "";
          const se = pos + sl;
          while (pos < se) s += String.fromCharCode(_load_u8(buf, pos++));
          name = s;
        } else if (ft === 0x42) {
          let sl = 0, sh = 0;
          for (;;) { const b = _load_u8(buf, pos++); sl |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          let s = "";
          const se = pos + sl;
          while (pos < se) s += String.fromCharCode(_load_u8(buf, pos++));
          email = s;
        }
      }
      res.push(new Person(id, score, balance, age, level, active, name, email));
    }
    return res;
  }

  let SINK = 0;
  function runBench(target: string, fmt: string, op: string, n: number, bytes: number, fn: () => number): void {
    const check = fn();
    let acc = 0;
    const wEnd = _now_ns() + 2e7;
    while (_now_ns() < wEnd) acc += fn();
    let reps = 1;
    for (;;) {
      const t0 = _now_ns();
      for (let r = 0; r < reps; r++) acc += fn();
      if (_now_ns() - t0 >= 2e7 || reps >= (1 << 21)) break;
      reps *= 2;
    }
    const samples: Array<number> = [];
    for (let k = 0; k < 11; k++) {
      const t0 = _now_ns();
      for (let r = 0; r < reps; r++) acc += fn();
      samples.push((_now_ns() - t0) / (reps * n));
    }
    SINK += acc;
    for (let i = 1; i < samples.length; i++) {
      const v = samples[i];
      let j = i - 1;
      while (j >= 0 && samples[j] > v) {
        samples[j + 1] = samples[j];
        j--;
      }
      samples[j + 1] = v;
    }
    print(
      "RESULT," + target + ",ts," + fmt + "," + op + "," + String(n) + "," +
      samples[0].toFixed(3) + "," + samples[5].toFixed(3) + "," + String(bytes) + "," + String(check)
    );
  }

  // ---- Typed FlatBuffers binary builder & zero-copy reader (exact person.fbs wire layout)
  // VTable for Person: vtable_len=20, table_len=48, fields at vtable offsets 4..18
  // Table layout (48B): [soffset_vtable:4][id:8@4? aligned->id@8,score@16,balance@24,age@32,level@36,name@40,email@44,active@48 -> wait: FlatBuffers aligns table fields!]
  // Let's write standard FlatBuffers table layout with vtable [len=20, obj_size=52, o_id=4, o_score=12, o_balance=20, o_age=28, o_level=32, o_active=36, o_name=40, o_email=44]
  function fbBuild(buf: c_ptr, bufCap: number, src: Array<Person>): number {
    "use unsafe";
    const n = src.length;
    let pos = bufCap;
    // Helper: write back-to-front (standard FlatBuffers format)
    const personOffs: Array<number> = [];
    // Shared vtable for Person (written once after first person, reused by all n people — exact FlatBuffers deduplication!)
    let sharedVt = 0;
    for (let i = 0; i < n; i++) {
      const p = src[i];
      // email string (len:u32 + bytes + NUL, 4B aligned)
      const em = p.email;
      const el = em.length;
      pos = (pos - (el + 1)) & ~3;
      const emData = pos;
      for (let k = 0; k < el; k++) _store_u8(buf, emData + k, em.charCodeAt(k));
      _store_u8(buf, emData + el, 0);
      pos -= 4;
      _store_u32(buf, pos, el);
      const emOff = pos;

      // name string
      const nm = p.name;
      const nl = nm.length;
      pos = (pos - (nl + 1)) & ~3;
      const nmData = pos;
      for (let k = 0; k < nl; k++) _store_u8(buf, nmData + k, nm.charCodeAt(k));
      _store_u8(buf, nmData + nl, 0);
      pos -= 4;
      _store_u32(buf, pos, nl);
      const nmOff = pos;

      // Person table: 48 bytes aligned to 8 (soffset@0, age@4, id@8, score@16, balance@24, level@32, name_off@36, email_off@40, active@44)
      pos = (pos - 48) & ~7;
      const tbl = pos;
      _store_i32(buf, tbl + 4, p.age);
      _store_u32(buf, tbl + 8, p.id >>> 0);
      _store_u32(buf, tbl + 12, Math.floor(p.id / 4294967296) >>> 0);
      _store_f64(buf, tbl + 16, p.score);
      _store_f64(buf, tbl + 24, p.balance);
      _store_i32(buf, tbl + 32, p.level);
      _store_i32(buf, tbl + 36, nmOff - (tbl + 36));
      _store_i32(buf, tbl + 40, emOff - (tbl + 40));
      _store_u8(buf, tbl + 44, p.active ? 1 : 0);

      if (sharedVt === 0) {
        pos = (pos - 20) & ~1;
        sharedVt = pos;
        // 10 uint16s: vt_size=20, tbl_size=48, id=8, score=16, balance=24, age=4, level=32, active=44, name=36, email=40
        _store_u32(buf, sharedVt, 20 | (48 << 16));
        _store_u32(buf, sharedVt + 4, 8 | (16 << 16));
        _store_u32(buf, sharedVt + 8, 24 | (4 << 16));
        _store_u32(buf, sharedVt + 12, 32 | (44 << 16));
        _store_u32(buf, sharedVt + 16, 36 | (40 << 16));
      }
      _store_i32(buf, tbl, tbl - sharedVt); // soffset_t = tbl - vtable
      personOffs.push(tbl);
    }
    // Vector of offsets [len:u32, uoffset_t * n]
    pos = (pos - (n * 4)) & ~3;
    const vecData = pos;
    for (let i = 0; i < n; i++) {
      const slot = vecData + i * 4;
      _store_u32(buf, slot, personOffs[i] - slot);
    }
    pos -= 4;
    _store_u32(buf, pos, n);
    const vecOff = pos;

    // Root PersonList table (8 bytes: soffset@0, vec_uoffset@4)
    pos = (pos - 8) & ~3;
    const rootTbl = pos;
    _store_u32(buf, rootTbl + 4, vecOff - (rootTbl + 4));
    // Root vtable (6 bytes: vt_size=6, tbl_size=8, people=4)
    pos = (pos - 8) & ~1;
    const rootVt = pos;
    _store_u32(buf, rootVt, 6 | (8 << 16));
    _store_u32(buf, rootVt + 4, 4);
    _store_i32(buf, rootTbl, rootTbl - rootVt);

    // Root uoffset at front
    pos = (pos - 4) & ~3;
    _store_u32(buf, pos, rootTbl - pos);
    return pos; // start offset in buf; size = bufCap - pos
  }

  function fbU16(buf: c_ptr, off: number): number {
    "use unsafe";
    return _load_u8(buf, off) | (_load_u8(buf, off + 1) << 8);
  }
  function fbField(buf: c_ptr, tbl: number, voff: number): number {
    "use unsafe";
    const vt = tbl - _load_i32(buf, tbl);
    const vtLen = fbU16(buf, vt);
    return voff < vtLen ? fbU16(buf, vt + voff) : 0;
  }

  function runSize(n: number): void {
    "use unsafe";
    const target = "static-hermes-typed";
    const src = makePeople(n);
    const perm = makePerm(n);
    const keyStr = "Asha K";

    // Precompute key words for "Asha K"
    const keyPtr = _alloc(16);
    _store_u32(keyPtr, 0, 6);
    for (let k = 0; k < 6; k++) _store_u8(keyPtr, 4 + k, keyStr.charCodeAt(k));
    const kw0 = _load_u32(keyPtr, 0);
    const kw1 = _load_u32(keyPtr, 4);
    const kw2 = _load_u32(keyPtr, 8);
    const kw3 = _load_u32(keyPtr, 12);
    _free(keyPtr);

    // 1. RAW TS (Static Hermes typed class)
    {
      const nat: Array<Person> = [];
      for (let i = 0; i < n; i++) {
        const p = src[i];
        nat.push(new Person(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email));
      }
      const estBytes = n * 96;
      runBench(target, "raw-ts", "scan", n, estBytes, (): number => {
        let s = 0;
        for (let i = 0; i < n; i++) {
          const p = nat[i];
          s += p.score + p.age;
        }
        return scoreCheck(s);
      });
      runBench(target, "raw-ts", "filter", n, estBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = nat[i];
          if (p.active && p.level > 5) c++;
        }
        return c;
      });
      runBench(target, "raw-ts", "random", n, estBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = nat[perm[i]];
          c += idMixNum(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(target, "raw-ts", "name_eq", n, estBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) if (nat[i].name === keyStr) c++;
        return c;
      });
      runBench(target, "raw-ts", "update", n, estBytes, (): number => {
        for (let i = 0; i < n; i++) {
          const p = nat[i];
          p.age += 1;
          p.score += 0.5;
        }
        return n;
      });
      runBench(target, "raw-ts", "build", n, estBytes, (): number => {
        const out: Array<Person> = [];
        for (let i = 0; i < n; i++) {
          const p = src[i];
          out.push(new Person(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email));
        }
        return out.length;
      });
    }

    // 2. REAKTOR-STRUCT (Static Hermes c_ptr direct binding)
    {
      const cap = RS_ROWS_OFF + n * 128 + 4096;
      const base = _alloc(cap);
      const rsBytes = rsBuild(base, src);

      runBench(target, "reaktor-struct", "scan", n, rsBytes, (): number => {
        "use unsafe";
        let s = 0;
        for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
          s += _load_f64(base, off + 8) + _load_i32(base, off + 24);
        }
        return scoreCheck(s);
      });
      runBench(target, "reaktor-struct", "filter", n, rsBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
          if (_load_u8(base, off + 32) !== 0 && _load_i32(base, off + 28) > 5) c++;
        }
        return c;
      });
      runBench(target, "reaktor-struct", "random", n, rsBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0; i < n; i++) {
          const off = RS_ROWS_OFF + perm[i] * RS_ROW_STRIDE;
          const lo = _load_u32(base, off);
          const hi = _load_u32(base, off + 4);
          const nlen = _load_u32(base, off + 40);
          const elen = _load_u32(base, off + 56);
          const e0 = elen <= 12 ? _load_u8(base, off + 60) : _load_u8(base, _load_u32(base, off + 68) * 8);
          c += ((lo ^ hi) & 0xffff) + nlen + e0;
        }
        return c;
      });
      runBench(target, "reaktor-struct", "name_eq", n, rsBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
          if (
            _load_u32(base, off + 40) === kw0 &&
            _load_u32(base, off + 44) === kw1 &&
            _load_u32(base, off + 48) === kw2 &&
            _load_u32(base, off + 52) === kw3
          ) c++;
        }
        return c;
      });
      runBench(target, "reaktor-struct", "verify", n, rsBytes, (): number => rsVerify(base, rsBytes));
      runBench(target, "reaktor-struct", "wire_scan", n, rsBytes, (): number => {
        "use unsafe";
        if (rsVerify(base, rsBytes) !== 0) return 0;
        let s = 0;
        for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
          s += _load_f64(base, off + 8) + _load_i32(base, off + 24);
        }
        return scoreCheck(s);
      });
      runBench(target, "reaktor-struct", "build", n, rsBytes, (): number => rsBuild(base, src));
      rsBuild(base, src);
      runBench(target, "reaktor-struct", "update", n, rsBytes, (): number => {
        "use unsafe";
        for (let i = 0, off = RS_ROWS_OFF; i < n; i++, off += RS_ROW_STRIDE) {
          _store_i32(base, off + 24, _load_i32(base, off + 24) + 1);
          _store_f64(base, off + 8, _load_f64(base, off + 8) + 0.5);
        }
        return n;
      });
      _free(base);
    }

    // 2b. FLATBUFFERS (Static Hermes typed binary vtable traversal over c_ptr)
    {
      const fbCap = n * 160 + 8192;
      const fbBuf = _alloc(fbCap);
      const fbStart = fbBuild(fbBuf, fbCap, src);
      const fbBytes = fbCap - fbStart;
      const rootTbl = fbStart + _load_u32(fbBuf, fbStart);
      const vField = fbField(fbBuf, rootTbl, 4);
      const vecOff = rootTbl + vField + _load_u32(fbBuf, rootTbl + vField);
      const vecData = vecOff + 4;

      runBench(target, "flatbuffers", "scan", n, fbBytes, (): number => {
        "use unsafe";
        let s = 0;
        for (let i = 0; i < n; i++) {
          const elemSlot = vecData + i * 4;
          const tbl = elemSlot + _load_u32(fbBuf, elemSlot);
          const os = fbField(fbBuf, tbl, 6);
          const oa = fbField(fbBuf, tbl, 10);
          const score = os !== 0 ? _load_f64(fbBuf, tbl + os) : 0.0;
          const age = oa !== 0 ? _load_i32(fbBuf, tbl + oa) : 0;
          s += score + age;
        }
        return scoreCheck(s);
      });
      runBench(target, "flatbuffers", "filter", n, fbBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0; i < n; i++) {
          const elemSlot = vecData + i * 4;
          const tbl = elemSlot + _load_u32(fbBuf, elemSlot);
          const oac = fbField(fbBuf, tbl, 14);
          const ol = fbField(fbBuf, tbl, 12);
          const active = oac !== 0 && _load_u8(fbBuf, tbl + oac) !== 0;
          const level = ol !== 0 ? _load_i32(fbBuf, tbl + ol) : 0;
          if (active && level > 5) c++;
        }
        return c;
      });
      runBench(target, "flatbuffers", "random", n, fbBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0; i < n; i++) {
          const elemSlot = vecData + perm[i] * 4;
          const tbl = elemSlot + _load_u32(fbBuf, elemSlot);
          const oid = fbField(fbBuf, tbl, 4);
          const on = fbField(fbBuf, tbl, 16);
          const oe = fbField(fbBuf, tbl, 18);
          const lo = oid !== 0 ? _load_u32(fbBuf, tbl + oid) : 0;
          const hi = oid !== 0 ? _load_u32(fbBuf, tbl + oid + 4) : 0;
          const nmOff = tbl + on + _load_u32(fbBuf, tbl + on);
          const nlen = _load_u32(fbBuf, nmOff);
          const emOff = tbl + oe + _load_u32(fbBuf, tbl + oe);
          const e0 = _load_u8(fbBuf, emOff + 4);
          c += ((lo ^ hi) & 0xffff) + nlen + e0;
        }
        return c;
      });
      runBench(target, "flatbuffers", "name_eq", n, fbBytes, (): number => {
        "use unsafe";
        let c = 0;
        for (let i = 0; i < n; i++) {
          const elemSlot = vecData + i * 4;
          const tbl = elemSlot + _load_u32(fbBuf, elemSlot);
          const on = fbField(fbBuf, tbl, 16);
          const nmOff = tbl + on + _load_u32(fbBuf, tbl + on);
          if (_load_u32(fbBuf, nmOff) === 6) {
            if (
              _load_u8(fbBuf, nmOff + 4) === 65 &&
              _load_u8(fbBuf, nmOff + 5) === 115 &&
              _load_u8(fbBuf, nmOff + 6) === 104 &&
              _load_u8(fbBuf, nmOff + 7) === 97 &&
              _load_u8(fbBuf, nmOff + 8) === 32 &&
              _load_u8(fbBuf, nmOff + 9) === 75
            ) c++;
          }
        }
        return c;
      });
      runBench(target, "flatbuffers", "build", n, fbBytes, (): number => fbCap - fbBuild(fbBuf, fbCap, src));
      fbBuild(fbBuf, fbCap, src);
      runBench(target, "flatbuffers", "update", n, fbBytes, (): number => {
        "use unsafe";
        for (let i = 0; i < n; i++) {
          const elemSlot = vecData + i * 4;
          const tbl = elemSlot + _load_u32(fbBuf, elemSlot);
          const oa = fbField(fbBuf, tbl, 10);
          const os = fbField(fbBuf, tbl, 6);
          _store_i32(fbBuf, tbl + oa, _load_i32(fbBuf, tbl + oa) + 1);
          _store_f64(fbBuf, tbl + os, _load_f64(fbBuf, tbl + os) + 0.5);
        }
        return n;
      });
      _free(fbBuf);
    }

    // 3. JSON (built-in Hermes JSON.stringify / JSON.parse)
    {
      const parts: Array<string> = [];
      for (let i = 0; i < n; i++) {
        const p = src[i];
        parts.push(
          '{"id":' + String(p.id) +
          ',"score":' + String(p.score) +
          ',"balance":' + String(p.balance) +
          ',"age":' + String(p.age) +
          ',"level":' + String(p.level) +
          ',"active":' + (p.active ? "true" : "false") +
          ',"name":"' + p.name +
          '","email":"' + p.email + '"}'
        );
      }
      const jsonStr: string = "[" + parts.join(",") + "]";
      const jsonBytes = jsonStr.length;
      const parsed: any = JSON.parse(jsonStr);

      runBench(target, "json", "scan", n, jsonBytes, (): number => {
        let s = 0;
        for (let i = 0; i < n; i++) s += parsed[i].score + parsed[i].age;
        return scoreCheck(s);
      });
      runBench(target, "json", "filter", n, jsonBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].active && parsed[i].level > 5) c++;
        return c;
      });
      runBench(target, "json", "random", n, jsonBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p: any = parsed[perm[i]];
          c += idMixNum(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(target, "json", "name_eq", n, jsonBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].name === keyStr) c++;
        return c;
      });
      runBench(target, "json", "decode", n, jsonBytes, (): number => JSON.parse(jsonStr).length);
      runBench(target, "json", "wire_scan", n, jsonBytes, (): number => {
        const arr: any = JSON.parse(jsonStr);
        let s = 0;
        for (let i = 0; i < n; i++) s += arr[i].score + arr[i].age;
        return scoreCheck(s);
      });
      runBench(target, "json", "build", n, jsonBytes, (): number => JSON.stringify(parsed).length);
      runBench(target, "json", "update", n, jsonBytes, (): number => {
        for (let i = 0; i < n; i++) {
          parsed[i].age += 1;
          parsed[i].score += 0.5;
        }
        return n;
      });
    }

    // 4. PROTOBUF (Static Hermes typed Proto3 wire codec over c_ptr)
    {
      const pbBuf = _alloc(n * 96 + 4096);
      const pbBytes = pbEncode(pbBuf, src);
      const parsed = pbDecode(pbBuf, pbBytes);

      runBench(target, "protobuf", "scan", n, pbBytes, (): number => {
        let s = 0;
        for (let i = 0; i < n; i++) { const p = parsed[i]; s += p.score + p.age; }
        return scoreCheck(s);
      });
      runBench(target, "protobuf", "filter", n, pbBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) { const p = parsed[i]; if (p.active && p.level > 5) c++; }
        return c;
      });
      runBench(target, "protobuf", "random", n, pbBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = parsed[perm[i]];
          c += idMixNum(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(target, "protobuf", "name_eq", n, pbBytes, (): number => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].name === keyStr) c++;
        return c;
      });
      runBench(target, "protobuf", "decode", n, pbBytes, (): number => pbDecode(pbBuf, pbBytes).length);
      runBench(target, "protobuf", "wire_scan", n, pbBytes, (): number => {
        const arr = pbDecode(pbBuf, pbBytes);
        let s = 0;
        for (let i = 0; i < n; i++) { const p = arr[i]; s += p.score + p.age; }
        return scoreCheck(s);
      });
      runBench(target, "protobuf", "build", n, pbBytes, (): number => pbEncode(pbBuf, src));
      runBench(target, "protobuf", "update", n, pbBytes, (): number => {
        for (let i = 0; i < n; i++) { const p = parsed[i]; p.age += 1; p.score += 0.5; }
        return n;
      });
      _free(pbBuf);
    }
  }

  runSize(256);
  runSize(20000);
  runSize(200000);
})();
