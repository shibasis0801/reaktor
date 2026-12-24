#pragma once

#include <reaktor/ffi/RffiAbi.h>
#include <array>
#include <cstdint>

namespace reaktor::ffi {

using NetKey = std::array<uint8_t, RFFI_NET_KEY_BYTES>;

const NetKey* local_net_key() noexcept;
bool accept_net_hello(int fd, const NetKey& key) noexcept;
bool dial_net_hello(int fd, const NetKey& key) noexcept;

} // namespace reaktor::ffi
