#include <reaktor/ffi/reaktor_ffi.hpp>

#include <atomic>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <map>
#include <optional>
#include <string>
#include <thread>
#include <vector>

namespace rs = reaktor::struct_v4;
namespace rffi = reaktor::ffi;

// ---- Plain C++26 types matching Kotlin's ScoreReq / ScoreTag / ScoreResp / ScoreService (0 macros!) ----

enum class ScoreTier : int32_t { BRONZE = 0, SILVER = 1, GOLD = 2 };

struct ScoreTag {
    std::string key;
    int32_t priority;
};

struct ScoreReq {
    int64_t userId;
    double weight;
    std::string label;
    int32_t count;
    std::vector<std::string> tags;
    std::optional<ScoreTag> primaryTag;
    std::map<std::string, double> scoresByRegion;
    ScoreTier tier;
};

struct ScoreResp {
    double score;
    std::string tag;
    bool accepted;
};

struct ScoreService {
    static constexpr std::string_view id = "demo.score";
    static constexpr uint32_t version = 1;

    ScoreResp evaluate(const ScoreReq& req) {
        double bonus = req.primaryTag.has_value() ? static_cast<double>(req.primaryTag->priority) : 0.0;
        double regional = 0.0;
        for (const auto& [_, v] : req.scoresByRegion) regional += v;
        return ScoreResp{
            .score = req.weight * static_cast<double>(req.count) + bonus + regional * 0.01,
            .tag = "cpp26:" + req.label,
            .accepted = req.tier != ScoreTier::BRONZE && req.count > 0,
        };
    }
};

static ScoreReq sample_req() {
    return ScoreReq{
        .userId = 42,
        .weight = 1.5,
        .label = "checkout-flow-long-string",
        .count = 10,
        .tags = {"fast", "verified", "multi-word-tag-string"},
        .primaryTag = ScoreTag{.key = "region", .priority = 7},
        .scoresByRegion = {{"in", 100.0}, {"us", 99.5}},
        .tier = ScoreTier::GOLD,
    };
}

static void run_unit_tests() {
    const ScoreReq req = sample_req();
    const uint64_t fp = rs::fingerprint_of<ScoreReq>();
    std::printf("CPP26_FINGERPRINT_SCOREREQ=0x%016llx\n", static_cast<unsigned long long>(fp));
    std::printf("CPP26_FINGERPRINT_SCORERESP=0x%016llx\n", static_cast<unsigned long long>(rs::fingerprint_of<ScoreResp>()));

    // 1. P2996 encode / verify / decode round-trip
    auto bytes = rs::encode(req);
    auto err = rs::verify_block(bytes.data(), bytes.size());
    assert(err.ok());

    auto decoded = rs::decode<ScoreReq>(bytes);
    assert(decoded.has_value());
    assert(decoded->userId == 42);
    assert(std::fabs(decoded->weight - 1.5) < 1e-12);
    assert(decoded->label == "checkout-flow-long-string");
    assert(decoded->count == 10);
    assert(decoded->tags.size() == 3 && decoded->tags[1] == "verified");
    assert(decoded->primaryTag.has_value() && decoded->primaryTag->key == "region" && decoded->primaryTag->priority == 7);
    assert(std::fabs(decoded->scoresByRegion.at("in") - 100.0) < 1e-12);
    assert(decoded->tier == ScoreTier::GOLD);

    // 2. Zero-copy ReflectedView<ScoreReq>
    auto v = rs::view<ScoreReq>(bytes);
    assert(v.has_value());
    assert(v->get<^^ScoreReq::userId>() == 42);
    assert(v->get<^^ScoreReq::label>() == "checkout-flow-long-string");
    assert(v->get<^^ScoreReq::primaryTag>()->priority == 7);

    // 3. Schema-less Struct (FlexBuffers-style!)
    auto dyn = rs::Struct::open(bytes);
    assert(dyn.has_value());
    assert(dyn->root().shape_name() == "ScoreReq");
    assert((*dyn)["userId"].as_i64() == 42);
    assert((*dyn)["label"].as_str() == "checkout-flow-long-string");
    assert((*dyn)["tags"][1].as_str() == "verified");
    assert((*dyn)["primaryTag"]["key"].as_str() == "region");
    assert((*dyn)["primaryTag"]["priority"].as_i64() == 7);
    assert(std::fabs((*dyn)["scoresByRegion"]["us"].as_f64().value() - 99.5) < 1e-12);
    std::string json = dyn->to_json();
    assert(json.find("\"label\":\"checkout-flow-long-string\"") != std::string::npos);

    // 4. Optional nested struct absent
    ScoreReq empty_req = req;
    empty_req.primaryTag = std::nullopt;
    empty_req.tags.clear();
    empty_req.scoresByRegion.clear();
    auto empty_bytes = rs::encode(empty_req);
    assert(rs::verify_block(empty_bytes.data(), empty_bytes.size()).ok());
    auto empty_dec = rs::decode<ScoreReq>(empty_bytes);
    assert(empty_dec.has_value() && !empty_dec->primaryTag.has_value());
    auto empty_dyn = rs::Struct::open(empty_bytes);
    assert(!empty_dyn->root().has("primaryTag"));
    assert((*empty_dyn)["primaryTag"].is_null());

    // 5. P2996 RPC export_service + Client across Tier 1 InProc, Tier 2 SHM, and Tier 3 Net!
    uint64_t rt = rffi_runtime_create();
    ScoreService svc;
    assert(rffi::export_service<ScoreService>(rt, svc) == RFFI_OK);

    // Tier 1 InProc
    auto cli_t1 = rffi::Client<ScoreService>::over_inproc(rt);
    auto r1 = cli_t1.call<^^ScoreService::evaluate>(req);
    assert(r1.has_value());
    assert(r1->tag == "cpp26:checkout-flow-long-string");
    assert(r1->accepted);
    assert(std::fabs(r1->score - (1.5 * 10 + 7.0 + 199.5 * 0.01)) < 1e-9);

    // Tier 2 SHM
    const char* shm_name = "cpp26_p2996_score";
    rffi_shm_channel_t* ch = rffi_shm_create(shm_name, 64u, 2u * 1024u * 1024u);
    assert(ch != nullptr);
    std::atomic<bool> stop{false};
    std::thread worker([&]() {
        while (!stop.load()) rffi_shm_serve_once(ch, rt, 1024u, 2000u);
    });
    auto cli_t2 = rffi::Client<ScoreService>::over_shm(ch);
    auto r2 = cli_t2.call<^^ScoreService::evaluate>(req);
    stop.store(true);
    worker.join();
    rffi_shm_close(ch, 1);
    assert(r2.has_value() && r2->tag == r1->tag && std::fabs(r2->score - r1->score) < 1e-9);

    // Tier 3 Net TCP
    uint16_t port = 0;
    rffi_net_server_t* srv = rffi_net_server_start(0, rt, &port);
    assert(srv != nullptr && port > 0);
    rffi_net_client_t* net_cli = rffi_net_client_connect("127.0.0.1", port);
    assert(net_cli != nullptr);
    auto cli_t3 = rffi::Client<ScoreService>::over_net(net_cli);
    auto r3 = cli_t3.call<^^ScoreService::evaluate>(req);
    assert(r3.has_value() && r3->tag == r1->tag && std::fabs(r3->score - r1->score) < 1e-9);
    rffi_net_client_close(net_cli);
    rffi_net_server_stop(srv);
    rffi_runtime_close(rt);

    std::printf("[PASS] C++26 P2996 Struct Reflection + Struct + Tier 1/2/3 RPC!\n");
}

int main(int argc, char** argv) {
    if (argc >= 2 && std::string_view(argv[1]) == "--serve-tcp") {
        uint16_t req_port = (argc >= 3) ? static_cast<uint16_t>(std::stoi(argv[2])) : 0;
        uint64_t rt = rffi_runtime_create();
        ScoreService svc;
        assert(rffi::export_service<ScoreService>(rt, svc) == RFFI_OK);
        uint16_t bound = 0;
        rffi_net_server_t* srv = rffi_net_server_start(req_port, rt, &bound);
        assert(srv != nullptr && bound > 0);
        std::printf("READY_PORT=%u\n", bound);
        std::fflush(stdout);
        // Wait for EOF on stdin to shut down cleanly
        std::string line;
        std::getline(std::cin, line);
        rffi_net_server_stop(srv);
        rffi_runtime_close(rt);
        return 0;
    }
    if (argc >= 3 && std::string_view(argv[1]) == "--call-tcp") {
        uint16_t port = static_cast<uint16_t>(std::stoi(argv[2]));
        rffi_net_client_t* cli = rffi_net_client_connect("127.0.0.1", port);
        assert(cli != nullptr);
        auto typed = rffi::Client<ScoreService>::over_net(cli);
        auto resp = typed.call<^^ScoreService::evaluate>(sample_req());
        assert(resp.has_value());
        auto resp_bytes = rs::encode(*resp);
        auto dyn = rs::Struct::open(resp_bytes);
        std::printf("CPP26_CALL_RESP=%s\n", dyn->to_json().c_str());
        rffi_net_client_close(cli);
        return 0;
    }
    if (argc >= 3 && std::string_view(argv[1]) == "--inspect-file") {
        std::ifstream in(argv[2], std::ios::binary | std::ios::ate);
        assert(in.good());
        size_t sz = static_cast<size_t>(in.tellg());
        std::vector<uint8_t> buf(sz);
        in.seekg(0);
        in.read(reinterpret_cast<char*>(buf.data()), static_cast<std::streamsize>(sz));
        auto dyn = rs::Struct::open(buf);
        assert(dyn.has_value());
        std::printf("SHAPE=%.*s FP=0x%016llx JSON=%s\n",
                    (int)dyn->root().shape_name().size(), dyn->root().shape_name().data(),
                    static_cast<unsigned long long>(dyn->root().shape_fingerprint()),
                    dyn->to_json().c_str());
        return 0;
    }
    run_unit_tests();
    return 0;
}
