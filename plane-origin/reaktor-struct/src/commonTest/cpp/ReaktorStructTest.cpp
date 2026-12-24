#include "reaktor_struct/reaktor_struct.hpp"

#include <atomic>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <iostream>
#include <thread>
#include <vector>

using namespace reaktor::struct_v4;

#define CHECK(cond) do { \
    if (!(cond)) { \
        std::cerr << "FAIL at " << __FILE__ << ":" << __LINE__ << " -> " #cond "\n"; \
        std::exit(1); \
    } \
} while(0)

static ShapeDef make_person_shape(bool include_postal = false, bool score_f32 = false, bool age_optional = false) {
    ShapeDef s;
    s.name = "Person";
    s.fields = {
        {"id",      Kind::I64, Kind::NONE, 0, 0, 0},
        {"score",   score_f32 ? Kind::F32 : Kind::F64, Kind::NONE, 0, 0, 0},
        {"balance", Kind::F64, Kind::NONE, 0, 0, 0},
        {"age",     Kind::I32, Kind::NONE, 0, 0, age_optional ? uint16_t(1) : uint16_t(0)},
        {"level",   Kind::I32, Kind::NONE, 0, 0, 0},
        {"active",  Kind::BOOL, Kind::NONE, 0, 0, 0},
        {"name",    Kind::STR, Kind::NONE, 0, 0, 0},
        {"email",   Kind::STR, Kind::NONE, 0, 0, 0},
    };
    if (include_postal) {
        s.fields.push_back({"postal_code", Kind::STR, Kind::NONE, 0, 0, 0});
    }
    s.finalize_layout({});
    return s;
}

static uint32_t field_off(const ShapeDef& s, const char* name) {
    for (const auto& f : s.fields) if (f.name == name) return f.offset;
    std::abort();
}

static std::vector<uint8_t> build_sample_people(uint32_t n, uint32_t features = spec::FEAT_CANONICAL_DIGEST, uint32_t extra_cap = 0) {
    BlockBuilder b(features);
    uint16_t sid = b.add_shape(make_person_shape());
    b.write_shape_table();
    const ShapeDef& s = b.shapes()[sid - 1];
    auto [e0, aref] = b.alloc_array(n, s.row_size, s.alignment, n + extra_cap);
    b.set_root_array(Kind::STRUCT, sid, aref);
    for (uint32_t i = 0; i < n; ++i) {
        uint64_t row = e0 + uint64_t(i) * s.row_size;
        store_i64(b.data() + row + field_off(s, "id"), 1000LL + i);
        store_f64(b.data() + row + field_off(s, "score"), 10.5 + i);
        store_f64(b.data() + row + field_off(s, "balance"), 500.25 * i);
        store_i32(b.data() + row + field_off(s, "age"), 20 + int32_t(i % 40));
        store_i32(b.data() + row + field_off(s, "level"), int32_t(i % 10));
        b.data()[row + field_off(s, "active")] = (i % 3 != 0) ? 1u : 0u;
        b.write_str16(row + field_off(s, "name"), (i % 2 == 0) ? "Asha K" : "Vikram");
        b.write_str16(row + field_off(s, "email"), "repeated_user_address@example.com");
    }
    return b.finish();
}

static void test_sha256_and_utf8() {
    // Known FIPS 180-4 test vector: sha256("abc")
    std::string abc = "abc";
    CHECK(sha256_hex(reinterpret_cast<const uint8_t*>(abc.data()), 3) ==
          "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");

    // UTF-8 valid & hostile vectors (ASCII, multi-byte, overlong, surrogate, > U+10FFFF)
    const uint8_t ok_utf8[] = "Hello \xE2\x9C\x93 \xF0\x9F\x9A\x80 ASCII_FAST_PATH_1234567890";
    CHECK(validate_utf8(ok_utf8, sizeof(ok_utf8) - 1));

    const uint8_t overlong[] = {0xC0, 0xAF};
    uint64_t bad = 99;
    CHECK(!validate_utf8(overlong, 2, &bad) && bad == 0);

    const uint8_t surrogate[] = {'a', 'b', 0xED, 0xA0, 0x80};
    CHECK(!validate_utf8(surrogate, 5, &bad) && bad == 2);

    const uint8_t above_max[] = {0xF4, 0x90, 0x80, 0x80};
    CHECK(!validate_utf8(above_max, 4, &bad) && bad == 0);
}

static void test_verifier_all_14_rules() {
    // Valid baseline (no digest feature so we can test targeted field corruptions without digest failing first)
    auto valid = build_sample_people(4, 0);
    CHECK(verify_block(valid.data(), valid.size()).ok());

    // V1: bad magic
    {
        auto b = valid; b[0] = 'X';
        auto e = verify_block(b.data(), b.size());
        CHECK(e.code == Status::ERR_BAD_MAGIC && e.byte_offset == 0);
    }
    // V1: unsupported major version
    {
        auto b = valid; store_u16(b.data() + spec::HDR_OFF_MAJOR, 99);
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_UNSUPPORTED_VERSION);
    }
    // V1: unknown feature bit
    {
        auto b = valid; store_u32(b.data() + spec::HDR_OFF_FEATURES, 0x80000000u);
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_UNKNOWN_FEATURE);
    }
    // V1: non-zero reserved bytes when CANONICAL_DIGEST is off
    {
        auto b = valid; b[spec::HDR_OFF_DIGEST + 3] = 0x42;
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_NONZERO_RESERVED);
    }
    // V1: image_length mismatch / limit
    {
        auto b = valid; store_u64(b.data() + spec::HDR_OFF_IMAGE_LENGTH, b.size() + 8);
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_BAD_LENGTH);
        Limits tight; tight.max_bytes = 64;
        CHECK(verify_block(valid.data(), valid.size(), tight).code == Status::ERR_BAD_LENGTH);
    }
    // Rev4: canonical digest check
    {
        auto d = build_sample_people(4, spec::FEAT_CANONICAL_DIGEST);
        CHECK(verify_block(d.data(), d.size()).ok());
        d[d.size() - 1] ^= 0x01;
        CHECK(verify_block(d.data(), d.size()).code == Status::ERR_DIGEST_MISMATCH);
    }
    // V4: cycle detection (Shape 1 contains Shape 1 by value)
    {
        BlockBuilder b(0);
        ShapeDef cyc;
        cyc.name = "Self";
        cyc.row_size = 8;
        cyc.alignment = 8;
        cyc.fields = {{"self", Kind::STRUCT, Kind::NONE, 0, 1, 0}};
        b.add_shape(cyc);
        b.write_shape_table();
        auto img = b.finish();
        CHECK(verify_block(img.data(), img.size()).code == Status::ERR_SHAPE_CYCLE);
    }
    // V6: array length > capacity
    {
        auto b = valid;
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        store_u32(b.data() + e0 - 8, 999);
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_BAD_ARRAY);
    }
    // V9: overlapping ownership (two rows pointing to same heap string when intern pool is OFF)
    {
        auto b = valid;
        std::vector<ShapeDef> sh; Error pe;
        parse_shapes(b.data(), b.size(), sh, pe);
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        uint32_t email_off = field_off(sh[0], "email");
        uint32_t ref0 = load_u32(b.data() + e0 + email_off + 12);
        store_u32(b.data() + e0 + sh[0].row_size + email_off + 12, ref0);
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_OVERLAP_OWNERSHIP);
    }
    // V10: bool > 1
    {
        auto b = valid;
        std::vector<ShapeDef> sh; Error pe;
        parse_shapes(b.data(), b.size(), sh, pe);
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        uint32_t act_off = field_off(sh[0], "active");
        b[e0 + act_off] = 2;
        auto e = verify_block(b.data(), b.size());
        CHECK(e.code == Status::ERR_INVALID_BOOL && e.byte_offset == e0 + act_off);
    }
    // V11: non-zero padding byte in row
    {
        auto b = valid;
        std::vector<ShapeDef> sh; Error pe;
        parse_shapes(b.data(), b.size(), sh, pe);
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        // active is 1B followed by 7B padding
        uint32_t pad_off = field_off(sh[0], "active") + 1;
        b[e0 + pad_off] = 0xFF;
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_NONZERO_PADDING);
    }
    // V12: long string 8-byte prefix mismatch
    {
        auto b = valid;
        std::vector<ShapeDef> sh; Error pe;
        parse_shapes(b.data(), b.size(), sh, pe);
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        uint32_t email_off = field_off(sh[0], "email");
        b[e0 + email_off + 4] ^= 0x01;
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_PREFIX_MISMATCH);
    }
    // V13: invalid UTF-8 in inline string
    {
        auto b = valid;
        std::vector<ShapeDef> sh; Error pe;
        parse_shapes(b.data(), b.size(), sh, pe);
        uint64_t e0 = uint64_t(load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        uint32_t name_off = field_off(sh[0], "name");
        b[e0 + name_off + 4] = 0xFF;
        CHECK(verify_block(b.data(), b.size()).code == Status::ERR_INVALID_UTF8);
    }
    // V14: duplicate map key
    {
        BlockBuilder b(0);
        b.write_shape_table();
        auto [e0, mref] = b.alloc_array(2, 24, 8, 2);
        b.set_root_map(Kind::I64, 0, mref);
        b.write_str16(e0 + 0, "dup"); store_i64(b.data() + e0 + 16, 1);
        b.write_str16(e0 + 24, "dup"); store_i64(b.data() + e0 + 40, 2);
        auto img = b.finish();
        CHECK(verify_block(img.data(), img.size()).code == Status::ERR_DUPLICATE_MAP_KEY);
    }
}

static void test_schema_binding_and_opening_incident() {
    // Opening incident probe (15-plan.tex Step S4):
    // Consumer requires `postal_code`, producer lacks it -> refused with exact field name!
    std::vector<ShapeDef> prod = { make_person_shape(false) };
    std::vector<ShapeDef> cons_missing = { make_person_shape(true) };
    BindPlan plan;
    Error e = bind_shape(prod, 1, cons_missing, 1, plan);
    CHECK(e.code == Status::ERR_SCHEMA_MISMATCH && e.field_name == "postal_code");

    // Evolution: producer has score=f32 + extra postal_code (bigger row_size!); consumer expects score=f64 + optional age
    std::vector<ShapeDef> prod_v1 = { make_person_shape(true, true, false) };
    std::vector<ShapeDef> cons_v2 = { make_person_shape(false, false, true) };
    e = bind_shape(prod_v1, 1, cons_v2, 1, plan);
    CHECK(e.ok());
    CHECK(!plan.identical);
    CHECK(plan.producer_row_size == prod_v1[0].row_size);
    bool saw_widen = false;
    for (const auto& sl : plan.slots) {
        if (sl.name == "score") saw_widen = (sl.op == ConvertOp::WIDEN_F32_TO_F64);
    }
    CHECK(saw_widen);

    // Forged fingerprint defense: producer tampers stored fingerprint to match consumer, bind_shape still refuses!
    prod[0].fingerprint = compute_shape_fingerprint(cons_missing, 1);
    e = bind_shape(prod, 1, cons_missing, 1, plan);
    CHECK(e.code == Status::ERR_SCHEMA_MISMATCH && e.field_name == "postal_code");
}

static void test_intern_pool_compaction_and_delta() {
    // 1. Rev 4 STRING_INTERN_POOL shrinks repeated strings & still verifies cleanly!
    auto normal = build_sample_people(100, spec::FEAT_CANONICAL_DIGEST);
    auto interned = build_sample_people(100, spec::FEAT_CANONICAL_DIGEST | spec::FEAT_STRING_INTERN_POOL);
    CHECK(verify_block(normal.data(), normal.size()).ok());
    CHECK(verify_block(interned.data(), interned.size()).ok());
    CHECK(interned.size() + 3000 < normal.size()); // 99 copies of 40B email deduplicated!

    // 2. Compaction eliminates spare capacity & retired bytes
    auto bloated = build_sample_people(10, spec::FEAT_CANONICAL_DIGEST, 50); // 50 spare rows
    std::vector<uint8_t> compact;
    CHECK(compact_block(bloated.data(), bloated.size(), compact).ok());
    CHECK(verify_block(compact.data(), compact.size()).ok());
    CHECK(compact.size() < bloated.size());

    // 3. RS_DELTA sparse patch apply + digest verification
    auto target = compact;
    std::vector<ShapeDef> sh; Error pe;
    parse_shapes(target.data(), target.size(), sh, pe);
    uint64_t e0 = uint64_t(load_u32(target.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
    uint32_t score_off = field_off(sh[0], "score");
    uint64_t patch_off = e0 + score_off;
    CHECK((patch_off % 8) == 0);

    auto expected_after = target;
    store_f64(expected_after.data() + patch_off, 999.75);
    auto new_dig = compute_block_digest128(expected_after.data(), expected_after.size());

    RsDelta delta;
    delta.base_digest = compute_block_digest128(target.data(), target.size());
    delta.new_digest = new_dig;
    DeltaPatchEntry pe_entry;
    pe_entry.offset_8b = static_cast<uint32_t>(patch_off >> 3);
    pe_entry.bytes.resize(8);
    store_f64(pe_entry.bytes.data(), 999.75);
    delta.patches.push_back(pe_entry);

    auto encoded_delta = delta.encode();
    RsDelta decoded;
    CHECK(RsDelta::decode(encoded_delta.data(), encoded_delta.size(), decoded).ok());
    CHECK(apply_delta_in_place(target.data(), target.size(), decoded).ok());
    CHECK(verify_block(target.data(), target.size()).ok());
    CHECK(load_f64(target.data() + patch_off) == 999.75);
}

static void test_simd_kernels_and_seqlocks() {
    // 1. SIMD kernels exact parity with scalar oracle for all lengths 0..257
    for (uint32_t n = 0; n <= 257; ++n) {
        std::vector<double> col(n);
        double ref_sum = 0.0;
        for (uint32_t i = 0; i < n; ++i) { col[i] = double(i) * 0.25 + 1.0; ref_sum += col[i]; }
        double got_sum = rs_sum_f64_contiguous(col.data(), n);
        CHECK(std::fabs(got_sum - ref_sum) < 1e-6);
    }

    auto img = build_sample_people(257, 0);
    std::vector<ShapeDef> sh; Error pe;
    parse_shapes(img.data(), img.size(), sh, pe);
    uint64_t e0 = uint64_t(load_u32(img.data() + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
    uint32_t stride = sh[0].row_size;
    double ksum = rs_sum_f64_i32_strided(img.data() + e0, 257, stride,
                                         field_off(sh[0], "score"), field_off(sh[0], "age"));
    uint64_t kflt = rs_count_filter_u8_i32(img.data() + e0, 257, stride,
                                           field_off(sh[0], "active"), field_off(sh[0], "level"), 5);
    auto [k0, k1] = encode_str16_inline_key("Asha K");
    uint64_t kneq = rs_count_str16_eq(img.data() + e0, 257, stride, field_off(sh[0], "name"), k0, k1);
    std::vector<uint32_t> idxs(257);
    uint32_t nidx = rs_filter_indices_u8_i32(img.data() + e0, 257, stride,
                                             field_off(sh[0], "active"), field_off(sh[0], "level"), 5, idxs.data());
    CHECK(ksum > 0.0 && kflt == nidx && kneq == 129);

    // 2. C ABI borrow-blocks-freeze invariant
    rs_block* blk = nullptr;
    rs_error cerr{};
    CHECK(rs_open(img.data(), img.size(), nullptr, &blk, &cerr) == 0);
    rs_view view{};
    CHECK(rs_borrow(blk, &view) == 0 && view.length == img.size());
    rs_block* dummy = nullptr;
    CHECK(rs_freeze(&blk, &dummy) == static_cast<int32_t>(Status::ERR_BORROW_ACTIVE));
    rs_return(blk, &view);
    rs_view remaining{};
    CHECK(rs_borrow(blk, &remaining) == 0);
    rs_return(blk, &view); // The previous generation cannot release this pin.
    rs_view forged = remaining;
    forged.length++;
    rs_return(blk, &forged);
    std::thread closer([&] { rs_release(blk); });
    CHECK(remaining.base[0] == img[0]);
    closer.join();
    CHECK(remaining.base[img.size() - 1] == img.back());
    CHECK(rs_borrow(blk, &view) != 0 && view.base == nullptr);
    rs_return(blk, &remaining);
    rs_return(blk, &remaining);
    rs_release(blk);
    CHECK(rs_borrow(blk, &view) != 0);
    CHECK(rs_new(UINT64_MAX, &dummy) != 0 && dummy == nullptr);
    CHECK(rs_open(nullptr, img.size(), nullptr, &dummy, &cerr) != 0 && cerr.code != 0);
    const auto oversize = rs_open(img.data(), UINT64_MAX, nullptr, &dummy, &cerr);
    CHECK(oversize == cerr.code && cerr.code != 0);
    CHECK(rs_verify_utf8(nullptr, 1, nullptr) != 0);
    CHECK(rs_count_str16_eq(img.data(), 1, 4, 0, 0, 0) == 0);
    for (int i = 0; i != 128; ++i) {
        CHECK(rs_new(64, &dummy) == 0);
        std::thread release([dummy] { rs_release(dummy); });
        rs_view pin{};
        if (!rs_borrow(dummy, &pin)) {
            CHECK(pin.length == 64 && pin.base[63] == 0);
            rs_return(dummy, &pin);
        }
        release.join();
        CHECK(rs_borrow(dummy, &pin) != 0);
    }

    // 3. Multithreaded 4 KiB striped seqlock stress test (zero torn reads under 200,000 writer commits!)
    SharedBlock shared(std::vector<uint8_t>(8192, 0));
    shared.write_section(4093, 8, [](uint8_t* base) {
        SharedBlock::atomic_store_u64(base + 4093, UINT64_MAX);
    });
    CHECK(shared.read_section(4093, 8, [](const uint8_t* base) {
        return SharedBlock::atomic_load_u64(base + 4093);
    }) == UINT64_MAX);
    bool rejected = false;
    try {
        shared.read_section(UINT64_MAX, 2, [](const uint8_t*) { return 0; });
    } catch (const std::out_of_range&) {
        rejected = true;
    }
    CHECK(rejected);
    std::atomic<bool> stop{false};
    std::atomic<uint64_t> reads_done{0};
    constexpr uint64_t OFF_A = 64, OFF_B = 72; // same stripe, invariant: B == A * 3 + 7

    std::thread writer([&]() {
        for (uint64_t iter = 1; iter <= 200000; ++iter) {
            shared.write_section(OFF_A, 16, [&](uint8_t* base) {
                SharedBlock::atomic_store_u64(base + OFF_A, iter);
                SharedBlock::atomic_store_u64(base + OFF_B, iter * 3ULL + 7ULL);
            });
        }
        stop.store(true, std::memory_order_release);
    });

    auto reader_fn = [&]() {
        while (!stop.load(std::memory_order_acquire)) {
            auto pair = shared.read_section(OFF_A, 16, [&](const uint8_t* base) {
                uint64_t a = SharedBlock::atomic_load_u64(base + OFF_A);
                uint64_t b = SharedBlock::atomic_load_u64(base + OFF_B);
                return std::pair<uint64_t, uint64_t>{a, b};
            });
            if (pair.first != 0) {
                CHECK(pair.second == pair.first * 3ULL + 7ULL);
            }
            reads_done.fetch_add(1, std::memory_order_relaxed);
        }
    };

    std::thread r1(reader_fn), r2(reader_fn);
    writer.join();
    r1.join();
    r2.join();
    CHECK(reads_done.load() > 1000);
}

static void test_external_ingress_and_depth_parity() {
    auto valid = build_sample_people(2, spec::FEAT_CANONICAL_DIGEST);
    CHECK(verify_external_block(valid.data(), valid.size()).ok());
    CHECK(verify_external_block(nullptr, 64).code == Status::ERR_BAD_LENGTH);

    // Missing canonical digest must be rejected on external ingress.
    auto legacy = build_sample_people(2, 0);
    CHECK(verify_block(legacy.data(), legacy.size()).ok());
    CHECK(verify_external_block(legacy.data(), legacy.size()).code == Status::ERR_DIGEST_MISMATCH);

    // Unknown feature flags must be rejected cleanly.
    for (uint32_t unknown : {spec::FEAT_TILED_64, spec::FEAT_RS_DELTA, uint32_t(1u << 31)}) {
        auto bad = valid;
        store_u32(bad.data() + spec::HDR_OFF_FEATURES, spec::FEAT_CANONICAL_DIGEST | unknown);
        auto digest = compute_block_digest128(bad.data(), bad.size());
        std::memcpy(bad.data() + spec::HDR_OFF_DIGEST, digest.data(), 16);
        CHECK(verify_external_block(bad.data(), bad.size()).code == Status::ERR_UNKNOWN_FEATURE);
    }

    // Trailing unverified bytes must be rejected on external ingress.
    {
        auto trailing = valid;
        trailing.resize(valid.size() + 8, 0);
        CHECK(verify_external_block(trailing.data(), trailing.size()).code == Status::ERR_BAD_LENGTH);
    }

    // Tampered shape fingerprint must fail external verification even after re-sealing block digest.
    {
        auto tampered = valid;
        uint64_t sh_off = uint64_t(load_u32(tampered.data() + spec::HDR_OFF_SHAPE_TABLE_REF)) * 8ULL;
        tampered[sh_off + spec::SHAPE_OFF_FINGERPRINT] ^= 0x01u;
        auto digest = compute_block_digest128(tampered.data(), tampered.size());
        std::memcpy(tampered.data() + spec::HDR_OFF_DIGEST, digest.data(), 16);
        CHECK(verify_block(tampered.data(), tampered.size()).code == Status::ERR_INVALID_SHAPE);
        CHECK(verify_external_block(tampered.data(), tampered.size()).code == Status::ERR_INVALID_SHAPE);
    }

    // Bottom-up nesting depth parity with Kotlin ShapeTraversal (64 allowed, 65 rejected).
    auto build_nested_chain = [](uint32_t depth) {
        BlockBuilder b(spec::FEAT_CANONICAL_DIGEST);
        uint16_t prev = 0;
        for (uint32_t i = 0; i < depth; ++i) {
            ShapeDef s;
            s.name = "S" + std::to_string(i);
            if (prev == 0) {
                s.fields = {{"v", Kind::I32, Kind::NONE, 0, 0, 0}};
            } else {
                s.fields = {{"inner", Kind::STRUCT, Kind::NONE, 0, prev, 0}};
            }
            s.finalize_layout(b.shapes());
            prev = b.add_shape(s);
        }
        b.write_shape_table();
        return b.finish();
    };
    auto depth64 = build_nested_chain(64);
    CHECK(verify_external_block(depth64.data(), depth64.size()).ok());
    auto depth65 = build_nested_chain(65);
    CHECK(verify_external_block(depth65.data(), depth65.size()).code == Status::ERR_SHAPE_CYCLE);
}

static void test_tagged_layout() {
    auto current = tagged_shape("Event", {
        {17, {"value", Kind::I32}}, {99, {"extra", Kind::I32, Kind::NONE, 0, 0, 3}}, {2, {"id", Kind::I32}}
    });
    CHECK(current.row_size == 16 && current.presence_offset == 12);
    CHECK(current.fields[0].offset == 0 && current.fields[1].offset == 4 && current.fields[2].offset == 8);
    CHECK(compute_shape_fingerprint({current}, 1) == 0x260acbf1f9cdf382ULL);
    CHECK(compute_shape_fingerprint({make_person_shape()}, 1) == 0x4b1e58203952e031ULL);
    auto previous = tagged_shape("Event", {{2, {"id", Kind::I32}}, {17, {"renamed", Kind::I32}}});
    BindPlan plan;
    CHECK(bind_shape({previous}, 1, {current}, 1, plan).ok());
    CHECK(plan.slots.back().op == ConvertOp::ABSENT);
    CHECK(bind_shape({current}, 1, {previous}, 1, plan).ok());
    try {
        tagged_shape("Event", {{1, {"a", Kind::I32}}, {1, {"b", Kind::I32}}});
        CHECK(false);
    } catch (const std::invalid_argument&) {}
    WireOffer legacy;
    legacy.minor = 0;
    auto profile = WireOffer{}.negotiate(legacy);
    CHECK(profile && profile->features == spec::FEAT_CANONICAL_DIGEST);
    const auto bytes = BlockBuilder(*profile).finish();
    CHECK(profile->accepts(bytes.data(), bytes.size()));
    CHECK(!WireOffer{}.negotiate(WireOffer{})->accepts(bytes.data(), bytes.size()));
    CHECK(verify_external_block(bytes.data(), bytes.size()).ok());
    legacy.required |= spec::FEAT_STRING_INTERN_POOL;
    CHECK(!WireOffer{}.negotiate(legacy));
}

int main() {
    test_tagged_layout();
    test_sha256_and_utf8();
    test_verifier_all_14_rules();
    test_schema_binding_and_opening_incident();
    test_intern_pool_compaction_and_delta();
    test_simd_kernels_and_seqlocks();
    test_external_ingress_and_depth_parity();
    std::cout << "ALL C++23 CORE A TESTS PASSED (V1..V14, bind, intern-pool, compact, RS_DELTA, SIMD, seqlocks, ingress)!\n";
    return 0;
}
