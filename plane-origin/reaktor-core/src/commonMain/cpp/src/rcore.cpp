#include "reaktor/core/rcore.h"

#include <algorithm>
#include <array>
#include <cstdint>
#include <expected>
#include <limits>
#include <span>
#include <string_view>
#include <utility>

namespace reaktor::core {
namespace {

template <class T>
using Result = std::expected<T, rcore_status>;

constexpr std::array<bool, RCORE_TRUTH_COUNT> kProvesHealth = {
    true, false, false, true, false, false, false, false, false,
};

constexpr std::array<uint32_t, RCORE_TRUTH_COUNT> kWeaknessRank = [] {
    std::array<uint32_t, RCORE_TRUTH_COUNT> ranks{};
    uint32_t next = 0;
    for (const bool healthy : {true, false}) {
        for (uint32_t truth = 0; truth < RCORE_TRUTH_COUNT; ++truth) {
            if (kProvesHealth[truth] == healthy) ranks[truth] = next++;
        }
    }
    return ranks;
}();

constexpr std::u16string_view kNodeNamespace = u"reaktor.node:";
constexpr char16_t kNamespaceTerminator = u':';
constexpr char16_t kPathSeparator = u'.';

struct Lane {
    uint64_t hash;
    uint64_t addend;
    uint64_t multiplier;

    constexpr void feed(uint16_t unit) noexcept { hash = (hash ^ (uint64_t{unit} + addend)) * multiplier; }
};

class StableHash {
public:
    constexpr void feed(uint16_t unit) noexcept {
        first_.feed(unit);
        second_.feed(unit);
    }

    constexpr void feed(std::u16string_view text) noexcept {
        for (const char16_t unit : text) feed(static_cast<uint16_t>(unit));
    }

    [[nodiscard]] constexpr rcore_uuid finish() const noexcept {
        return {
            (first_.hash & 0xffffffffffff0fffULL) | 0x5000ULL,
            (second_.hash & 0x3fffffffffffffffULL) | 0x8000000000000000ULL,
        };
    }

private:
    Lane first_{0xcbf29ce484222325ULL, 0ULL, 0x100000001b3ULL};
    Lane second_{0x100000001b3ULL, 0x9e3779b97f4a7c15ULL, 0xc2b2ae3d27d4eb4fULL};
};

/* Strict RFC 3629 decoding into UTF-16 code units: overlongs, surrogates and truncation are refused. */
template <class Sink>
constexpr bool decode_utf8(std::span<const unsigned char> bytes, Sink &&sink) noexcept {
    std::size_t at = 0;
    while (at < bytes.size()) {
        const uint32_t lead = bytes[at];
        if (lead < 0x80) {
            sink(static_cast<uint16_t>(lead));
            ++at;
            continue;
        }
        const std::size_t length = lead >= 0xf0 ? 4 : lead >= 0xe0 ? 3 : lead >= 0xc0 ? 2 : 0;
        if (length == 0 || lead > 0xf4 || at + length > bytes.size()) return false;
        uint32_t point = lead & (0x7fU >> length);
        for (std::size_t offset = 1; offset < length; ++offset) {
            const uint32_t next = bytes[at + offset];
            if ((next & 0xc0U) != 0x80U) return false;
            point = (point << 6U) | (next & 0x3fU);
        }
        constexpr std::array<uint32_t, 5> kSmallest = {0, 0, 0x80, 0x800, 0x10000};
        if (point < kSmallest[length] || point > 0x10ffff || (point >= 0xd800 && point <= 0xdfff)) return false;
        if (point >= 0x10000) {
            sink(static_cast<uint16_t>(0xd800 + ((point - 0x10000) >> 10U)));
            sink(static_cast<uint16_t>(0xdc00 + ((point - 0x10000) & 0x3ffU)));
        } else {
            sink(static_cast<uint16_t>(point));
        }
        at += length;
    }
    return true;
}

struct Utf16 {
    using Unit = uint16_t;

    static constexpr bool feed(std::span<const Unit> text, StableHash &hash) noexcept {
        for (const Unit unit : text) hash.feed(unit);
        return true;
    }
};

struct Utf8 {
    using Unit = unsigned char;

    static constexpr bool feed(std::span<const Unit> text, StableHash &hash) noexcept {
        return decode_utf8(text, [&hash](uint16_t unit) { hash.feed(unit); });
    }
};

template <class Unit>
constexpr std::span<const Unit> trim(std::span<const Unit> text) noexcept {
    std::size_t begin = 0;
    std::size_t end = text.size();
    while (begin < end && text[begin] == kPathSeparator) ++begin;
    while (end > begin && text[end - 1] == kPathSeparator) --end;
    return text.subspan(begin, end - begin);
}

template <class Unit>
constexpr bool borrow(const void *data, std::size_t length, std::span<const Unit> &text) noexcept {
    if (data == nullptr) {
        text = {};
        return length == 0;
    }
    text = std::span<const Unit>(static_cast<const Unit *>(data), length);
    return true;
}

template <class Encoding>
constexpr Result<rcore_uuid> stable_uuid(std::span<const typename Encoding::Unit> space,
                                         std::span<const typename Encoding::Unit> name) noexcept {
    if (space.empty() || space.back() != kNamespaceTerminator) return std::unexpected(RCORE_INVALID_ARGUMENT);
    StableHash hash;
    if (!Encoding::feed(space, hash) || !Encoding::feed(name, hash)) return std::unexpected(RCORE_INVALID_ARGUMENT);
    return hash.finish();
}

template <class Encoding>
constexpr Result<rcore_uuid> stable_node_id(std::span<const typename Encoding::Unit> parent,
                                            std::span<const typename Encoding::Unit> name) noexcept {
    const auto path = trim(parent);
    const auto leaf = trim(name);
    StableHash hash;
    hash.feed(kNodeNamespace);
    if (!Encoding::feed(path, hash)) return std::unexpected(RCORE_INVALID_ARGUMENT);
    if (!path.empty() && !leaf.empty()) hash.feed(static_cast<uint16_t>(kPathSeparator));
    if (!Encoding::feed(leaf, hash)) return std::unexpected(RCORE_INVALID_ARGUMENT);
    return hash.finish();
}

constexpr std::array<uint16_t, 36> canonical_text(const rcore_uuid &id) noexcept {
    constexpr std::string_view kDigits = "0123456789abcdef";
    std::array<uint16_t, 36> text{};
    std::size_t at = 0;
    for (int nibble = 0; nibble < 32; ++nibble) {
        if (nibble == 8 || nibble == 12 || nibble == 16 || nibble == 20) text[at++] = u'-';
        const uint64_t half = nibble < 16 ? id.most : id.least;
        const auto shift = static_cast<unsigned>(60 - 4 * (nibble % 16));
        text[at++] = static_cast<uint16_t>(kDigits[(half >> shift) & 0xfU]);
    }
    return text;
}

constexpr bool valid(const rcore_clock_reading &reading) noexcept {
    return reading.wall_millis >= 0 && reading.counter <= RCORE_CLOCK_MAX_COUNTER && reading.reserved == 0;
}

constexpr Result<rcore_clock_reading> carry(int64_t wall, uint64_t counter) noexcept {
    if (counter <= RCORE_CLOCK_MAX_COUNTER) return rcore_clock_reading{wall, static_cast<uint32_t>(counter), 0};
    if (wall == std::numeric_limits<int64_t>::max()) return std::unexpected(RCORE_INVALID_ARGUMENT);
    return rcore_clock_reading{wall + 1, 0, 0};
}

constexpr Result<rcore_clock_reading> monotonic_next(const rcore_clock_reading &last, int64_t now) noexcept {
    const int64_t time = std::max<int64_t>(now, 0);
    if (time > last.wall_millis) return rcore_clock_reading{time, 0, 0};
    return carry(last.wall_millis, uint64_t{last.counter} + 1);
}

constexpr Result<rcore_clock_reading> observe(const rcore_clock_reading &local, const rcore_clock_reading &remote,
                                              int64_t now, int64_t max_drift) noexcept {
    const int64_t time = std::max<int64_t>(now, 0);
    if (remote.wall_millis > time && remote.wall_millis - time > max_drift) return std::unexpected(RCORE_REJECTED);
    const int64_t wall = std::max({local.wall_millis, remote.wall_millis, time});
    const bool local_leads = wall == local.wall_millis;
    const bool remote_leads = wall == remote.wall_millis;
    uint64_t counter = 0;
    if (local_leads && remote_leads) {
        counter = uint64_t{std::max(local.counter, remote.counter)} + 1;
    } else if (local_leads) {
        counter = uint64_t{local.counter} + 1;
    } else if (remote_leads) {
        counter = uint64_t{remote.counter} + 1;
    }
    return carry(wall, counter);
}

template <class T>
rcore_status emit(const Result<T> &result, T *out) noexcept {
    if (!result) return result.error();
    *out = *result;
    return RCORE_OK;
}

template <class Encoding>
rcore_status uuid_entry(const void *space, std::size_t space_length, const void *name, std::size_t name_length,
                        rcore_uuid *id) noexcept {
    std::span<const typename Encoding::Unit> spaceText;
    std::span<const typename Encoding::Unit> nameText;
    if (id == nullptr || !borrow(space, space_length, spaceText) || !borrow(name, name_length, nameText)) {
        return RCORE_INVALID_ARGUMENT;
    }
    return emit(stable_uuid<Encoding>(spaceText, nameText), id);
}

template <class Encoding>
rcore_status node_entry(const void *parent, std::size_t parent_length, const void *name, std::size_t name_length,
                        rcore_uuid *id) noexcept {
    std::span<const typename Encoding::Unit> parentText;
    std::span<const typename Encoding::Unit> nameText;
    if (id == nullptr || !borrow(parent, parent_length, parentText) || !borrow(name, name_length, nameText)) {
        return RCORE_INVALID_ARGUMENT;
    }
    return emit(stable_node_id<Encoding>(parentText, nameText), id);
}

}  // namespace
}  // namespace reaktor::core

using namespace reaktor::core;

extern "C" {

uint32_t rcore_abi_version(void) noexcept { return RCORE_ABI_VERSION; }

uint64_t rcore_spec_fingerprint(void) noexcept { return RCORE_SPEC_FINGERPRINT; }

rcore_status rcore_truth_rank(uint32_t truth, uint32_t *rank) noexcept {
    if (truth >= RCORE_TRUTH_COUNT || rank == nullptr) return RCORE_INVALID_ARGUMENT;
    *rank = kWeaknessRank[truth];
    return RCORE_OK;
}

rcore_status rcore_truth_join(uint32_t first, uint32_t second, uint32_t *joined) noexcept {
    if (first >= RCORE_TRUTH_COUNT || second >= RCORE_TRUTH_COUNT || joined == nullptr) return RCORE_INVALID_ARGUMENT;
    *joined = kWeaknessRank[second] > kWeaknessRank[first] ? second : first;
    return RCORE_OK;
}

rcore_status rcore_truth_join_all(const uint32_t *truths, size_t count, uint32_t *joined) noexcept {
    std::span<const uint32_t> classes;
    if (joined == nullptr || !borrow(truths, count, classes)) return RCORE_INVALID_ARGUMENT;
    if (std::ranges::any_of(classes, [](uint32_t truth) { return truth >= RCORE_TRUTH_COUNT; })) {
        return RCORE_INVALID_ARGUMENT;
    }
    uint32_t weakest = classes.empty() ? RCORE_TRUTH_UNKNOWN : classes.front();
    for (const uint32_t truth : classes) {
        if (kWeaknessRank[truth] > kWeaknessRank[weakest]) weakest = truth;
    }
    *joined = weakest;
    return RCORE_OK;
}

rcore_status rcore_stable_uuid(const uint16_t *space, size_t space_length, const uint16_t *name, size_t name_length,
                               rcore_uuid *id) noexcept {
    return uuid_entry<Utf16>(space, space_length, name, name_length, id);
}

rcore_status rcore_stable_uuid_utf8(const char *space, size_t space_length, const char *name, size_t name_length,
                                    rcore_uuid *id) noexcept {
    return uuid_entry<Utf8>(space, space_length, name, name_length, id);
}

rcore_status rcore_stable_node_id(const uint16_t *parent, size_t parent_length, const uint16_t *name,
                                  size_t name_length, rcore_uuid *id) noexcept {
    return node_entry<Utf16>(parent, parent_length, name, name_length, id);
}

rcore_status rcore_stable_node_id_utf8(const char *parent, size_t parent_length, const char *name,
                                       size_t name_length, rcore_uuid *id) noexcept {
    return node_entry<Utf8>(parent, parent_length, name, name_length, id);
}

rcore_status rcore_stable_child_id(const rcore_uuid *parent, const uint16_t *name, size_t name_length,
                                   rcore_uuid *id) noexcept {
    std::span<const uint16_t> nameText;
    if (parent == nullptr || id == nullptr || !borrow(name, name_length, nameText)) return RCORE_INVALID_ARGUMENT;
    const auto text = canonical_text(*parent);
    return emit(stable_node_id<Utf16>(std::span<const uint16_t>(text), nameText), id);
}

rcore_status rcore_clock_monotonic_next(const rcore_clock_reading *last, int64_t now_millis,
                                        rcore_clock_reading *next) noexcept {
    if (last == nullptr || next == nullptr || !valid(*last)) return RCORE_INVALID_ARGUMENT;
    return emit(monotonic_next(*last, now_millis), next);
}

rcore_status rcore_clock_observe(const rcore_clock_reading *local, const rcore_clock_reading *remote,
                                 int64_t now_millis, int64_t max_drift_millis, rcore_clock_reading *next) noexcept {
    if (local == nullptr || remote == nullptr || next == nullptr) return RCORE_INVALID_ARGUMENT;
    if (!valid(*local) || !valid(*remote) || max_drift_millis < 0) return RCORE_INVALID_ARGUMENT;
    return emit(observe(*local, *remote, now_millis, max_drift_millis), next);
}

rcore_status rcore_clock_compare(const rcore_clock_reading *first, const rcore_clock_reading *second,
                                 int32_t *order) noexcept {
    if (first == nullptr || second == nullptr || order == nullptr) return RCORE_INVALID_ARGUMENT;
    if (!valid(*first) || !valid(*second)) return RCORE_INVALID_ARGUMENT;
    const auto left = std::pair{first->wall_millis, first->counter};
    const auto right = std::pair{second->wall_millis, second->counter};
    *order = left < right ? -1 : (right < left ? 1 : 0);
    return RCORE_OK;
}

}  // extern "C"
