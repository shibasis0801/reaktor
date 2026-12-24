"""RFFI/1.1 binding for opaque unary payloads. Regenerate with generate.py."""
import struct

# BEGIN RFD1
ServiceHash = 0xf28e90691cccd775
ContractHash = 0xbc83468f523923aa
Op_echo = 0x05abc90f
Op_timed = 0x2c49abb9
Op_Ze7Za9Zba = 0x76c57594
Op_watch = 0x7bd149ad
_SUPPORTED = frozenset([Op_echo, Op_Ze7Za9Zba])
# END RFD1


class RemoteFailure(Exception):
    def __init__(self, status):
        self.status = status
        super().__init__(f"RFFI status {status}")


class Binding:
    def __init__(self, service, contract, limit):
        if (service, contract) != (ServiceHash, ContractHash):
            raise ValueError("contract drift")
        if type(limit) is not int or not 64 <= limit <= 16777216:
            raise ValueError("frame limit")
        self._limit = limit

    @staticmethod
    def _op(op):
        if type(op) is not int or op not in _SUPPORTED:
            raise NotImplementedError("unsupported operation or required capability")

    def _encode(self, kind, call, value, payload):
        if type(call) is not int or not 1 <= call <= 0xffffffff or not isinstance(payload, bytes):
            raise ValueError("invalid call or payload")
        if len(payload) > self._limit - 16:
            raise ValueError("oversize")
        return struct.pack("<2sBBIII", b"RF", kind, 0, call, value, len(payload)) + payload

    def _decode(self, kind, call, frame):
        if type(call) is not int or not call or not isinstance(frame, bytes) or not 16 <= len(frame) <= self._limit:
            raise ValueError("invalid call or size")
        magic, tag, flags, received, word, size = struct.unpack_from("<2sBBIII", frame)
        if (magic, tag, flags, received, size) != (b"RF", kind, 0, call, len(frame) - 16):
            raise ValueError("invalid envelope")
        return word

    def request(self, op, call, payload):
        self._op(op)
        return self._encode(0x11, call, op, payload)

    def read_request(self, op, call, frame):
        self._op(op)
        if self._decode(0x11, call, frame) != op:
            raise ValueError("operation drift")
        return frame[16:]

    def answer(self, call, payload):
        return self._encode(0x12, call, 0, payload)

    def read_answer(self, call, frame):
        status = self._decode(0x12, call, frame)
        if status:
            raise RemoteFailure(status)
        return frame[16:]
