#include "reaktor/work/rwork.h"

#include <array>
#include <bit>
#include <cstring>
#include <string>
#include <string_view>

namespace {

constexpr std::array<uint32_t, 64> round_constants{
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
};

using State = std::array<uint32_t, 8>;
using Schedule = std::array<uint32_t, 64>;
constexpr State initial_state{
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
};

uint32_t read_word(const uint8_t *input) noexcept {
    return (uint32_t{input[0]} << 24) | (uint32_t{input[1]} << 16) | (uint32_t{input[2]} << 8) | input[3];
}

Schedule schedule(const uint8_t *block) noexcept {
    Schedule words{};
    for (size_t i = 0; i < 16; ++i) words[i] = read_word(block + i * 4);
    for (size_t i = 16; i < words.size(); ++i) {
        const auto x = words[i - 15];
        const auto y = words[i - 2];
        const auto s0 = std::rotr(x, 7) ^ std::rotr(x, 18) ^ (x >> 3);
        const auto s1 = std::rotr(y, 17) ^ std::rotr(y, 19) ^ (y >> 10);
        words[i] = words[i - 16] + s0 + words[i - 7] + s1;
    }
    return words;
}

void compress(State &state, const uint8_t *block) noexcept {
    const auto words = schedule(block);
    auto [a, b, c, d, e, f, g, h] = state;
    for (size_t i = 0; i < words.size(); ++i) {
        const auto s1 = std::rotr(e, 6) ^ std::rotr(e, 11) ^ std::rotr(e, 25);
        const auto s0 = std::rotr(a, 2) ^ std::rotr(a, 13) ^ std::rotr(a, 22);
        const auto choice = (e & f) ^ (~e & g);
        const auto majority = (a & b) ^ (a & c) ^ (b & c);
        const auto next = h + s1 + choice + round_constants[i] + words[i];
        h = g;
        g = f;
        f = e;
        e = d + next;
        d = c;
        c = b;
        b = a;
        a = next + s0 + majority;
    }
    const State result{a, b, c, d, e, f, g, h};
    for (size_t i = 0; i < state.size(); ++i) state[i] += result[i];
}

void compress_tail(State &state, const uint8_t *input, size_t offset, size_t length) noexcept {
    std::array<uint8_t, 64> block{};
    const auto remaining = length - offset;
    if (remaining != 0) std::memcpy(block.data(), input + offset, remaining);
    block[remaining] = 0x80;
    if (remaining >= 56) {
        compress(state, block.data());
        block.fill(0);
    }
    const auto bit_length = static_cast<uint64_t>(length) * 8;
    for (size_t i = 0; i < 8; ++i) block[63 - i] = static_cast<uint8_t>(bit_length >> (i * 8));
    compress(state, block.data());
}


void sha256_hex(std::string_view identity, char *out) noexcept {
    constexpr char digits[] = "0123456789abcdef";
    const auto *input = reinterpret_cast<const uint8_t *>(identity.data());
    const auto length = identity.size();
    State state = initial_state;
    size_t offset = 0;
    for (; length - offset >= 64; offset += 64) compress(state, input + offset);
    compress_tail(state, input, offset, length);
    for (size_t i = 0; i < 64; ++i) out[i] = digits[(state[i / 8] >> (28 - i % 8 * 4)) & 0xfu];
    out[64] = '\0';
}

bool valid(rwork_utf8 text) noexcept {
    return text.data || text.length == 0;
}

std::string_view view(rwork_utf8 text) noexcept {
    return {text.data ? text.data : "", text.length};
}

size_t utf16_length(std::string_view text) noexcept {
    size_t length = 0;
    for (unsigned char byte : text) {
        if ((byte & 0xc0u) != 0x80u) length += byte >= 0xf0u ? 2u : 1u;
    }
    return length;
}

std::string effect_identity(const rwork_effect_key_input &input) {
    const auto scope = view(input.scope_key);
    const auto run = view(input.run_id);
    const auto origin = view(input.has_effect_path_override ? input.effect_path_override : input.step_path);
    if (input.effect_epoch == 0 && input.action == RWORK_ACTION_FORWARD) {
        std::string identity("reaktor-effect-v1");
        for (const auto field : {scope, run, origin}) {
            identity.push_back('\0');
            identity.append(field);
        }
        return identity;
    }
    const std::string_view action = input.action == RWORK_ACTION_FORWARD ? "Forward" : "Undo";
    const std::string epoch = std::to_string(input.effect_epoch);
    std::string identity("reaktor-effect-v2");
    identity.push_back('\0');
    for (const auto field : {scope, run, origin, action, std::string_view(epoch)}) {
        identity.append(std::to_string(utf16_length(field)));
        identity.push_back(':');
        identity.append(field);
    }
    return identity;
}

} // namespace

rwork_status rwork_effect_key(const rwork_effect_key_input *input, char *out, size_t out_cap) noexcept try {
    if (!input || !out || !valid(input->scope_key) || !valid(input->run_id) || !valid(input->step_path) ||
        (input->has_effect_path_override && !valid(input->effect_path_override)) || input->action > RWORK_ACTION_UNDO) {
        return RWORK_ERR_INVALID_ARGUMENT;
    }
    if (out_cap < 65u) return RWORK_ERR_BUFFER_TOO_SMALL;
    sha256_hex(effect_identity(*input), out);
    return RWORK_OK;
} catch (...) {
    return RWORK_ERR_INTERNAL;
}
