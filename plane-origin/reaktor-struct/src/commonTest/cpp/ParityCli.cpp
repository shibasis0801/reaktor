#include "reaktor_struct/reaktor_struct.hpp"

#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

using namespace reaktor::struct_v4;

namespace {

struct XorShift32 {
    uint32_t s;
    uint32_t next() {
        uint32_t x = s;
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        s = x;
        return x;
    }
};

static const char* FIRST_NAMES[16] = {
    "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
    "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya"
};

ShapeDef make_person_shape() {
    ShapeDef s;
    s.name = "Person";
    s.fields = {
        {"id",      Kind::I64,  Kind::NONE, 0, 0, 0},
        {"score",   Kind::F64,  Kind::NONE, 0, 0, 0},
        {"balance", Kind::F64,  Kind::NONE, 0, 0, 0},
        {"age",     Kind::I32,  Kind::NONE, 0, 0, 0},
        {"level",   Kind::I32,  Kind::NONE, 0, 0, 0},
        {"active",  Kind::BOOL, Kind::NONE, 0, 0, 0},
        {"name",    Kind::STR,  Kind::NONE, 0, 0, 0},
        {"email",   Kind::STR,  Kind::NONE, 0, 0, 0},
    };
    s.finalize_layout({});
    return s;
}

std::vector<uint8_t> build_person_list(uint32_t n, uint32_t features) {
    BlockBuilder b(features, 128 + size_t(n) * 128);
    ShapeDef ps = make_person_shape();
    uint16_t sid = b.add_shape(ps);
    b.write_shape_table();

    // Find canonical offsets from finalized shape
    auto off_of = [&](const char* fname) -> uint32_t {
        for (const auto& f : b.shapes()[sid - 1].fields) {
            if (f.name == fname) return f.offset;
        }
        std::abort();
    };
    uint32_t o_id = off_of("id"), o_score = off_of("score"), o_bal = off_of("balance"),
             o_age = off_of("age"), o_lvl = off_of("level"), o_act = off_of("active"),
             o_name = off_of("name"), o_email = off_of("email");
    uint32_t row_sz = b.shapes()[sid - 1].row_size;
    uint32_t row_al = b.shapes()[sid - 1].alignment;

    auto [elem0, aref] = b.alloc_array(n, row_sz, row_al, n);
    b.set_root_array(Kind::STRUCT, sid, aref);

    XorShift32 rng{42u};
    for (uint32_t i = 0; i < n; ++i) {
        uint32_t r1 = rng.next(), r2 = rng.next(), r3 = rng.next(), r4 = rng.next();
        int64_t id = 1000000000000LL + int64_t(i) * 7919LL;
        double score = double(r1 % 100000u) / 1000.0;
        double balance = double(r2 % 10000000u) / 100.0;
        int32_t age = 18 + int32_t(r3 % 63u);
        int32_t level = int32_t((r3 >> 8) % 10u);
        uint8_t active = ((r3 >> 16) % 10u) < 7u ? 1u : 0u;
        std::string first = FIRST_NAMES[r4 & 15u];
        std::string name = ((r4 >> 4) & 3u) != 0u
            ? first + " " + char('A' + ((r4 >> 6) % 26u))
            : first;
        std::string lower = first;
        lower[0] = char(lower[0] + ('a' - 'A'));
        std::string email = lower + std::to_string((r4 >> 12) % 100000u) + "@example.com";

        uint64_t row = elem0 + uint64_t(i) * row_sz;
        store_i64(b.data() + row + o_id, id);
        store_f64(b.data() + row + o_score, score);
        store_f64(b.data() + row + o_bal, balance);
        store_i32(b.data() + row + o_age, age);
        store_i32(b.data() + row + o_lvl, level);
        b.data()[row + o_act] = active;
        b.write_str16(row + o_name, name);
        b.write_str16(row + o_email, email);
    }
    return b.finish();
}

std::vector<uint8_t> build_optional_map_fixture() {
    BlockBuilder b(spec::FEAT_CANONICAL_DIGEST, 1024);
    ShapeDef inner;
    inner.name = "Tag";
    inner.fields = {
        {"code", Kind::I32, Kind::NONE, 0, 0, 0},
        {"label", Kind::STR, Kind::NONE, 0, 0, 0},
    };
    inner.finalize_layout({});
    uint16_t tag_id = b.add_shape(inner);

    ShapeDef outer;
    outer.name = "Node";
    outer.fields = {
        {"id", Kind::I64, Kind::NONE, 0, 0, 0},
        {"note", Kind::STR, Kind::NONE, 0, 0, 1},       // optional bit 0
        {"score", Kind::F64, Kind::NONE, 0, 0, 2},      // optional bit 1
        {"tag", Kind::STRUCT, Kind::NONE, 0, tag_id, 0},
        {"meta", Kind::MAP, Kind::I64, 0, 0, 0},
    };
    outer.finalize_layout(b.shapes());
    uint16_t node_id = b.add_shape(outer);
    b.write_shape_table();

    const ShapeDef& S = b.shapes()[node_id - 1];
    const ShapeDef& T = b.shapes()[tag_id - 1];
    auto off_of = [](const ShapeDef& sh, const char* fn) -> uint32_t {
        for (const auto& f : sh.fields) if (f.name == fn) return f.offset;
        std::abort();
    };

    uint64_t row = b.alloc_heap(S.row_size, S.alignment);
    b.set_root_ref(node_id, static_cast<uint32_t>(row >> 3));

    store_i64(b.data() + row + off_of(S, "id"), 9876543210LL);
    // note (bit 0) present, score (bit 1) absent (must stay zero)
    b.data()[row + S.presence_offset] = 0x01u;
    b.write_str16(row + off_of(S, "note"), "hello-dual-core-parity-long-string!");

    uint64_t tag_off = row + off_of(S, "tag");
    store_i32(b.data() + tag_off + off_of(T, "code"), 77);
    b.write_str16(tag_off + off_of(T, "label"), "alpha");

    // Map<String, Int64>: entry = Str16 (16B) + I64 (8B) = 24B, align 8
    auto [me0, mref] = b.alloc_array(2, 24, 8, 2);
    store_u32(b.data() + row + off_of(S, "meta"), mref);
    b.write_str16(me0, "latency_nanos_p99");
    store_i64(b.data() + me0 + 16, 1530LL);
    b.write_str16(me0 + 24, "tokens");
    store_i64(b.data() + me0 + 24 + 16, 42000LL);

    return b.finish();
}

bool write_file(const std::string& path, const std::vector<uint8_t>& data) {
    std::ofstream ofs(path, std::ios::binary);
    if (!ofs) return false;
    ofs.write(reinterpret_cast<const char*>(data.data()), static_cast<std::streamsize>(data.size()));
    return ofs.good();
}

bool read_file(const std::string& path, std::vector<uint8_t>& out) {
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs) return false;
    auto sz = ifs.tellg();
    ifs.seekg(0);
    out.resize(static_cast<size_t>(sz));
    if (sz > 0) ifs.read(reinterpret_cast<char*>(out.data()), sz);
    return ifs.good();
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "Usage:\n"
                  << "  rs_parity_cli build-person <n> <features> <out.bin>\n"
                  << "  rs_parity_cli build-complex <out.bin>\n"
                  << "  rs_parity_cli verify <in.bin>\n"
                  << "  rs_parity_cli compact <in.bin> <out.bin>\n";
        return 2;
    }
    std::string cmd = argv[1];
    if (cmd == "build-person" && argc == 5) {
        uint32_t n = static_cast<uint32_t>(std::stoul(argv[2]));
        uint32_t feat = static_cast<uint32_t>(std::stoul(argv[3]));
        auto img = build_person_list(n, feat);
        if (!write_file(argv[4], img)) return 1;
        std::cout << img.size() << "," << sha256_hex(img.data(), img.size()) << "\n";
        return 0;
    }
    if (cmd == "build-complex" && argc == 3) {
        auto img = build_optional_map_fixture();
        if (!write_file(argv[2], img)) return 1;
        std::cout << img.size() << "," << sha256_hex(img.data(), img.size()) << "\n";
        return 0;
    }
    if (cmd == "verify" && argc == 3) {
        std::vector<uint8_t> img;
        if (!read_file(argv[2], img)) return 1;
        Error err = verify_block(img.data(), img.size());
        std::cout << static_cast<int32_t>(err.code) << ","
                  << spec::status_name(err.code) << ","
                  << err.byte_offset << ","
                  << err.field_name << "\n";
        return 0;
    }
    if (cmd == "verify-list" && argc == 3) {
        std::ifstream list(argv[2]);
        if (!list) return 1;
        std::string line;
        while (std::getline(list, line)) {
            if (line.empty()) continue;
            std::vector<uint8_t> img;
            if (!read_file(line, img)) return 1;
            Error err = verify_block(img.data(), img.size());
            std::cout << line << "|"
                      << static_cast<int32_t>(err.code) << ","
                      << spec::status_name(err.code) << ","
                      << err.byte_offset << "\n";
        }
        return 0;
    }
    if (cmd == "compact" && argc == 4) {
        std::vector<uint8_t> img, out;
        if (!read_file(argv[2], img)) return 1;
        Error err = compact_block(img.data(), img.size(), out);
        if (!err.ok()) {
            std::cerr << "compact failed: " << spec::status_name(err.code) << "\n";
            return 1;
        }
        if (!write_file(argv[3], out)) return 1;
        std::cout << out.size() << "," << sha256_hex(out.data(), out.size()) << "\n";
        return 0;
    }
    return 2;
}
