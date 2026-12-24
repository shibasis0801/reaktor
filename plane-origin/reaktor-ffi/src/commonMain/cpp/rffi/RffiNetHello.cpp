#include "RffiNetHello.hpp"
#include "RffiStructVerify.hpp"

#include <reaktor_struct/crypto.hpp>
#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <optional>
#include <poll.h>
#include <span>
#include <sys/socket.h>
#include <unistd.h>

namespace reaktor::ffi {
namespace {

using Clock = std::chrono::steady_clock;
using Nonce = std::array<uint8_t, 32>;
using Mac = std::array<uint8_t, 32>;
constexpr auto kHelloTimeout = std::chrono::seconds(2);
constexpr std::array<uint8_t, 4> kHelloMagic{'R', 'F', 'T', '1'};
constexpr size_t kPrefixBytes = kHelloMagic.size() + 1;
enum class Stage : uint8_t { Challenge = 1, ClientProof = 2, ServerProof = 3 };

bool random_bytes(std::span<uint8_t> bytes) noexcept {
    const int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    while (!bytes.empty()) {
        const ssize_t count = ::read(fd, bytes.data(), bytes.size());
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
        bytes = bytes.subspan(static_cast<size_t>(count));
    }
    ::close(fd);
    return bytes.empty();
}

Mac transcript_mac(const NetKey& key, Stage role, const Nonce& server, const Nonce& client) noexcept {
    constexpr size_t block_bytes = 64;
    std::array<uint8_t, block_bytes + kPrefixBytes + 2 * Nonce{}.size()> inner{};
    std::array<uint8_t, block_bytes + Mac{}.size()> outer{};
    std::fill_n(inner.begin(), block_bytes, 0x36);
    std::fill_n(outer.begin(), block_bytes, 0x5c);
    for (size_t i = 0; i < key.size(); ++i) {
        inner[i] ^= key[i];
        outer[i] ^= key[i];
    }
    auto cursor = std::copy(kHelloMagic.begin(), kHelloMagic.end(), inner.begin() + block_bytes);
    *cursor++ = static_cast<uint8_t>(role);
    cursor = std::copy(server.begin(), server.end(), cursor);
    std::copy(client.begin(), client.end(), cursor);
    const auto digest = struct_v4::sha256(inner.data(), inner.size());
    std::copy(digest.begin(), digest.end(), outer.begin() + block_bytes);
    return struct_v4::sha256(outer.data(), outer.size());
}

bool matches_mac(const Mac& expected, std::span<const uint8_t, Mac{}.size()> actual) noexcept {
    uint8_t difference = 0;
    for (size_t i = 0; i < expected.size(); ++i) difference |= expected[i] ^ actual[i];
    return difference == 0;
}

bool transfer(int fd, std::span<uint8_t> bytes, bool writing, Clock::time_point deadline) noexcept {
    while (!bytes.empty()) {
        const auto remaining = deadline - Clock::now();
        if (remaining <= Clock::duration::zero()) return false;
        pollfd socket{fd, static_cast<short>(writing ? POLLOUT : POLLIN), 0};
        const int ready = ::poll(&socket, 1, static_cast<int>(std::chrono::ceil<std::chrono::milliseconds>(remaining).count()));
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) return false;
#ifdef MSG_NOSIGNAL
        constexpr int send_flags = MSG_DONTWAIT | MSG_NOSIGNAL;
#else
        constexpr int send_flags = MSG_DONTWAIT;
#endif
        const ssize_t count = writing ? ::send(fd, bytes.data(), bytes.size(), send_flags)
                                      : ::recv(fd, bytes.data(), bytes.size(), MSG_DONTWAIT);
        if (count < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (count <= 0) return false;
        bytes = bytes.subspan(static_cast<size_t>(count));
    }
    return true;
}

template<size_t Size>
bool send_hello(int fd, Stage stage, const std::array<uint8_t, Size>& body, Clock::time_point deadline) noexcept {
    const rffi_frame_header_t header{pack_frame_word0(RFFI_KIND_HANDSHAKE, 0), 0, 0, kPrefixBytes + Size};
    std::array<uint8_t, sizeof(header) + kPrefixBytes + Size> bytes{};
    std::memcpy(bytes.data(), &header, sizeof(header));
    auto cursor = std::copy(kHelloMagic.begin(), kHelloMagic.end(), bytes.begin() + sizeof(header));
    *cursor++ = static_cast<uint8_t>(stage);
    std::copy(body.begin(), body.end(), cursor);
    return transfer(fd, bytes, true, deadline);
}

template<size_t Size>
bool read_hello(int fd, Stage stage, std::array<uint8_t, Size>& body, Clock::time_point deadline) noexcept {
    std::array<uint8_t, sizeof(rffi_frame_header_t)> bytes{};
    if (!transfer(fd, bytes, false, deadline)) return false;
    rffi_frame_header_t header{};
    std::memcpy(&header, bytes.data(), bytes.size());
    if (header.magic_ver_kind_flags != pack_frame_word0(RFFI_KIND_HANDSHAKE, 0) || header.call_id != 0 ||
        header.op_id_or_status != 0 || header.payload_len != kPrefixBytes + Size) return false;

    std::array<uint8_t, kPrefixBytes + Size> payload{};
    if (!transfer(fd, payload, false, deadline) || !std::equal(kHelloMagic.begin(), kHelloMagic.end(), payload.begin()) ||
        payload[kHelloMagic.size()] != static_cast<uint8_t>(stage)) return false;
    std::copy(payload.begin() + kPrefixBytes, payload.end(), body.begin());
    return true;
}

} // namespace

const NetKey* local_net_key() noexcept {
    static const auto key = []() -> std::optional<NetKey> {
        NetKey generated{};
        if (!random_bytes(generated)) return std::nullopt;
        return generated;
    }();
    return key ? &*key : nullptr;
}

bool accept_net_hello(int fd, const NetKey& key) noexcept {
    const auto deadline = Clock::now() + kHelloTimeout;
    Nonce server{};
    std::array<uint8_t, Nonce{}.size() + Mac{}.size()> proof{};
    if (!random_bytes(server) || !send_hello(fd, Stage::Challenge, server, deadline) ||
        !read_hello(fd, Stage::ClientProof, proof, deadline)) return false;

    Nonce client{};
    std::copy_n(proof.begin(), client.size(), client.begin());
    const auto expected = transcript_mac(key, Stage::ClientProof, server, client);
    if (!matches_mac(expected, std::span(proof).last<Mac{}.size()>())) return false;
    return send_hello(fd, Stage::ServerProof, transcript_mac(key, Stage::ServerProof, server, client), deadline);
}

bool dial_net_hello(int fd, const NetKey& key) noexcept {
    const auto deadline = Clock::now() + kHelloTimeout;
    Nonce server{};
    Nonce client{};
    if (!read_hello(fd, Stage::Challenge, server, deadline) || !random_bytes(client)) return false;

    std::array<uint8_t, Nonce{}.size() + Mac{}.size()> proof{};
    const auto mac = transcript_mac(key, Stage::ClientProof, server, client);
    std::copy(mac.begin(), mac.end(), std::copy(client.begin(), client.end(), proof.begin()));
    Mac received{};
    return send_hello(fd, Stage::ClientProof, proof, deadline) && read_hello(fd, Stage::ServerProof, received, deadline) &&
        matches_mac(transcript_mac(key, Stage::ServerProof, server, client), received);
}

} // namespace reaktor::ffi
