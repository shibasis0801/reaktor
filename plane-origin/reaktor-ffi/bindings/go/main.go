package main

/*
#cgo CFLAGS: -I../../src/commonMain/cpp/include
#include <reaktor/ffi/RffiAbi.h>
*/
import "C"
import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"time"
	"unsafe"
)

type payloadJSON struct {
	A int64 `json:"a"`
	B int64 `json:"b"`
	C int64 `json:"c"`
	D int64 `json:"d"`
}

type sumJSON struct {
	Sum int64 `json:"sum"`
}

func makeRstrBlock(a, b, c, d int64) []byte {
	buf := make([]byte, 96)
	binary.LittleEndian.PutUint32(buf[0:], 0x52535452)
	buf[4] = 4
	buf[6] = 64
	binary.LittleEndian.PutUint32(buf[12:], 96)
	binary.LittleEndian.PutUint32(buf[16:], 64)
	binary.LittleEndian.PutUint32(buf[24:], 64)
	binary.LittleEndian.PutUint32(buf[32:], 32)
	binary.LittleEndian.PutUint64(buf[64:], uint64(a))
	binary.LittleEndian.PutUint64(buf[72:], uint64(b))
	binary.LittleEndian.PutUint64(buf[80:], uint64(c))
	binary.LittleEndian.PutUint64(buf[88:], uint64(d))
	return buf
}

func main() {
	rt := C.rffi_runtime_create()
	defer C.rffi_runtime_close(rt)
	C.rffi_register_builtin_ops(rt)

	req := makeRstrBlock(10, 20, 30, 40)
	resp := make([]byte, 128)
	n := C.rffi_call_sync_len(rt, 2, (*C.uint8_t)(unsafe.Pointer(&req[0])), 96, (*C.uint8_t)(unsafe.Pointer(&resp[0])), 128)
	if n != 72 || binary.LittleEndian.Uint64(resp[64:]) != 100 {
		panic(fmt.Sprintf("unexpected result %d", n))
	}

	// Warmup
	for i := 0; i < 10000; i++ {
		C.rffi_call_sync_len(rt, 2, (*C.uint8_t)(unsafe.Pointer(&req[0])), 96, (*C.uint8_t)(unsafe.Pointer(&resp[0])), 128)
	}

	// 1. Single unbatched cgo crossing
	const iters = 500000
	t0 := time.Now()
	var chk1 uint64
	for i := 0; i < iters; i++ {
		w := C.rffi_call_sync_len(rt, 2, (*C.uint8_t)(unsafe.Pointer(&req[0])), 96, (*C.uint8_t)(unsafe.Pointer(&resp[0])), 128)
		chk1 += binary.LittleEndian.Uint64(resp[64:]) + uint64(w)
	}
	singleNs := float64(time.Since(t0).Nanoseconds()) / float64(iters)

	// 2. Batched rffi_batch_call (64 calls per cgo crossing!)
	const B = 64
	reqSlab := make([]byte, B*96)
	respSlab := make([]byte, B*80)
	items := make([]C.rffi_batch_item_t, B)
	for j := 0; j < B; j++ {
		copy(reqSlab[j*96:], req)
		items[j].op_id = 2
		items[j].req_off = C.uint32_t(j * 96)
		items[j].req_len = 96
	}
	const bIters = 40000
	t0 = time.Now()
	var chk2 uint64
	for i := 0; i < bIters; i++ {
		C.rffi_batch_call(rt, &items[0], B, (*C.uint8_t)(unsafe.Pointer(&reqSlab[0])), B*96, (*C.uint8_t)(unsafe.Pointer(&respSlab[0])), B*80)
		chk2 += binary.LittleEndian.Uint64(respSlab[items[0].resp_off+64:])
	}
	batchNs := float64(time.Since(t0).Nanoseconds()) / float64(bIters*B)

	// 3. JSON marshal/unmarshal baseline
	const jIters = 100000
	p := payloadJSON{10, 20, 30, 40}
	t0 = time.Now()
	var chkJ int64
	for i := 0; i < jIters; i++ {
		raw, _ := json.Marshal(p)
		var d payloadJSON
		_ = json.Unmarshal(raw, &d)
		out, _ := json.Marshal(sumJSON{d.A + d.B + d.C + d.D})
		var res sumJSON
		_ = json.Unmarshal(out, &res)
		chkJ += res.Sum
	}
	jsonNs := float64(time.Since(t0).Nanoseconds()) / float64(jIters)

	fmt.Printf("GO_TIER1 cgo_single_ns=%.2f cgo_batch64_ns=%.2f json_ns=%.2f batch_amortize=%.1fx speedup_vs_json=%.1fx chk=%d:%d:%d\n",
		singleNs, batchNs, jsonNs, singleNs/batchNs, jsonNs/batchNs, chk1, chk2, chkJ)
}
