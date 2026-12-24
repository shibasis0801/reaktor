// Compile the production translation units together to observe private state without exporting test hooks.
#include "RffiRegistry.cpp"
#include "RffiShmRing.cpp"
#include "RffiNetTransport.cpp"
#include <iostream>

using namespace reaktor::ffi;

static void lifecycle() {
    RuntimeSlot slot;
    slot.in_use = true;
    slot.gen_state = 1ull << 32;
    auto active = [&] { return slot.gen_state.load() & kActiveMask64; };
    std::cout << "RffiLifecycle Init active " << active() << '\n';
    if (!slot.try_acquire(1)) std::abort();
    std::cout << "RffiLifecycle TryAcquire active " << active() << '\n';
    slot.release();
    std::cout << "RffiLifecycle ReleaseHandler active " << active() << '\n';
}

static void publication() {
    ShmChannel channel;
    channel.layout.ring_entries = 2;
    channel.layout.ring_mask = 1;
    ShmRingControl control;
    RffiShmDescriptor ring[2]{};
    const auto record = [&](const char* step) {
        std::cout << "RffiShmRing " << step << " tail " << control.tail.load() << '\n';
    };
    record("Init");
    RffiShmDescriptor request{};
    request.call_id = 1;
    record("ProdWritePayload");
    publish(&channel, &control, ring, request);
    if (ring[0].call_id != request.call_id) std::abort();
    record("ProdPublishTail");
    record("ProdCheckDoorbell");
}

static void credits() {
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, pair)) std::abort();
    std::mutex tx;
    rffi_stream_ctx_t stream;
    stream.fd = pair[0];
    stream.tx_mu = &tx;
    stream.credit_flow = true;
    stream.credits = 2;
    std::cout << "RffiNetPipeline Init credits " << stream.credits << '\n';
    for (int i = 0; i < 2; ++i) {
        if (!rffi_stream_emit(&stream, nullptr, 0, 0)) std::abort();
        std::cout << "RffiNetPipeline ClientSendHop credits " << stream.credits << '\n';
    }
    close(pair[0]);
    close(pair[1]);
}

int main() {
    lifecycle();
    publication();
    credits();
    for (auto kind : {0, 1, 7, 15}) {
        for (auto flags : {0, 127, 255}) std::cout << "word " << pack_frame_word0(kind, flags) << '\n';
    }
}
