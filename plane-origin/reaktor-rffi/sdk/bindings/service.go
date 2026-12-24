// Package binding implements opaque RFFI/1.1 unary payloads.
package binding

import (
	"encoding/binary"
	"errors"
	"fmt"
)

// BEGIN RFD1
const ServiceHash uint64 = 0xf28e90691cccd775
const ContractHash uint64 = 0xbc83468f523923aa
const Op_echo uint32 = 0x05abc90f
const Op_timed uint32 = 0x2c49abb9
const Op_Ze7Za9Zba uint32 = 0x76c57594
const Op_watch uint32 = 0x7bd149ad

func supported(op uint32) bool { return op == Op_echo || op == Op_Ze7Za9Zba }

// END RFD1

type Binding struct{ limit int }
type RemoteFailure uint32

func (e RemoteFailure) Error() string { return fmt.Sprintf("RFFI status %d", uint32(e)) }

var ErrInvalid = errors.New("invalid RFFI contract or envelope")
var ErrUnsupported = errors.New("unsupported RFFI operation or required capability")

func Bind(service, contract uint64, limit int) (Binding, error) {
	if service != ServiceHash || contract != ContractHash || limit < 64 || limit > 16777216 {
		return Binding{}, ErrInvalid
	}
	return Binding{limit}, nil
}

func (b Binding) encode(kind byte, call, value uint32, payload []byte) ([]byte, error) {
	if call == 0 || len(payload) > b.limit-16 {
		return nil, ErrInvalid
	}
	frame := make([]byte, 16+len(payload))
	copy(frame, []byte{0x52, 0x46, kind, 0})
	binary.LittleEndian.PutUint32(frame[4:], call)
	binary.LittleEndian.PutUint32(frame[8:], value)
	binary.LittleEndian.PutUint32(frame[12:], uint32(len(payload)))
	copy(frame[16:], payload)
	return frame, nil
}

func (b Binding) decode(kind byte, call uint32, frame []byte) (uint32, error) {
	get := binary.LittleEndian.Uint32
	if call == 0 || len(frame) < 16 || len(frame) > b.limit || get(frame) != 0x4652|uint32(kind)<<16 ||
		get(frame[4:]) != call || get(frame[12:]) != uint32(len(frame)-16) {
		return 0, ErrInvalid
	}
	return get(frame[8:]), nil
}

func (b Binding) Request(op, call uint32, payload []byte) ([]byte, error) {
	if !supported(op) {
		return nil, ErrUnsupported
	}
	return b.encode(0x11, call, op, payload)
}

func (b Binding) ReadRequest(op, call uint32, frame []byte) ([]byte, error) {
	if !supported(op) {
		return nil, ErrUnsupported
	}
	if value, err := b.decode(0x11, call, frame); err != nil || value != op {
		return nil, ErrInvalid
	}
	return append([]byte(nil), frame[16:]...), nil
}

func (b Binding) Answer(call uint32, payload []byte) ([]byte, error) {
	return b.encode(0x12, call, 0, payload)
}

func (b Binding) ReadAnswer(call uint32, frame []byte) ([]byte, error) {
	status, err := b.decode(0x12, call, frame)
	if err != nil {
		return nil, err
	}
	if status != 0 {
		return nil, RemoteFailure(status)
	}
	return append([]byte(nil), frame[16:]...), nil
}
