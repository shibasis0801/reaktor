#pragma once

#include <reaktor/ffi/RffiAbi.h>
#include <reaktor_struct/delta.hpp>
#include <reaktor_struct/reflect.hpp>

#include <cstdint>
#include <cstring>
#include <functional>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace reaktor::ffi {

namespace reflect_detail {

inline uint32_t compute_op_id(std::string_view service_id, uint32_t version, std::string_view method_name) {
    std::string key;
    key.reserve(service_id.size() + 16 + method_name.size());
    key += service_id;
    key += '@';
    key += std::to_string(version);
    key += '/';
    key += method_name;
    return rffi_fnv1a32(key.data(), static_cast<uint32_t>(key.size()));
}

inline uint32_t write_encoded_response(const std::vector<uint8_t>& encoded, rffi_out_buf_t* out_resp) {
    if (encoded.size() > UINT32_MAX) return RFFI_ERR_OUTCOME_UNKNOWN;
    const uint32_t needed = static_cast<uint32_t>(encoded.size());
    if (needed > out_resp->cap && !rffi_out_buf_reserve(out_resp, needed)) {
        out_resp->len = needed;
        return RFFI_ERR_OUTCOME_UNKNOWN;
    }
    if (!encoded.empty()) {
        std::memcpy(out_resp->data, encoded.data(), encoded.size());
    }
    out_resp->len = needed;
    return RFFI_OK;
}

#if REAKTOR_HAS_P2996_REFLECTION

template <typename ServiceT, std::meta::info Method>
uint32_t trampoline(void* user_ctx, rffi_slice_t req, rffi_out_buf_t* out_resp) {
    auto* impl = static_cast<ServiceT*>(user_ctx);
    constexpr auto params = std::define_static_array(std::meta::parameters_of(Method));
    static_assert(params.size() == 1, "RFFI reflected unary method must take exactly 1 request parameter");
    using ReqT = typename[:std::meta::remove_cvref(std::meta::type_of(params[0])):];
    using RespT = typename[:std::meta::return_type_of(Method):];

    auto decoded = reaktor::struct_v4::decode<ReqT>(req.data, req.len);
    if (!decoded.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;

    RespT resp = impl->[:Method:](*decoded);
    auto encoded = reaktor::struct_v4::encode<RespT>(resp);
    return write_encoded_response(encoded, out_resp);
}

#endif // REAKTOR_HAS_P2996_REFLECTION

template <typename ServiceT, typename ReqT, typename RespT, RespT (ServiceT::*Method)(const ReqT&)>
uint32_t member_trampoline_cref(void* user_ctx, rffi_slice_t req, rffi_out_buf_t* out_resp) {
    auto* impl = static_cast<ServiceT*>(user_ctx);
    auto decoded = reaktor::struct_v4::decode<ReqT>(req.data, req.len);
    if (!decoded.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;
    RespT resp = (impl->*Method)(*decoded);
    auto encoded = reaktor::struct_v4::encode<RespT>(resp);
    return write_encoded_response(encoded, out_resp);
}

template <typename ServiceT, typename ReqT, typename RespT, RespT (ServiceT::*Method)(ReqT)>
uint32_t member_trampoline_val(void* user_ctx, rffi_slice_t req, rffi_out_buf_t* out_resp) {
    auto* impl = static_cast<ServiceT*>(user_ctx);
    auto decoded = reaktor::struct_v4::decode<ReqT>(req.data, req.len);
    if (!decoded.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;
    RespT resp = (impl->*Method)(std::move(*decoded));
    auto encoded = reaktor::struct_v4::encode<RespT>(resp);
    return write_encoded_response(encoded, out_resp);
}

} // namespace reflect_detail

/**
 * C++20/23/26 portable unary handler export (works on Apple Clang, Android NDK, GCC, and P2996 toolchains).
 * Uses `reaktor::struct_v4::decode<ReqT>` / `encode<RespT>` (automatically selecting P2996 or Clang AST `reflect_traits`).
 */
template <typename ServiceT, typename ReqT, typename RespT, typename HandlerFn>
uint32_t export_unary(uint64_t rt_handle, std::string_view method_name, HandlerFn fn) {
    auto* box = new HandlerFn(std::move(fn));
    auto trampoline = [](void* ctx, rffi_slice_t req, rffi_out_buf_t* out_resp) -> uint32_t {
        auto* f = static_cast<HandlerFn*>(ctx);
        auto decoded = reaktor::struct_v4::decode<ReqT>(req.data, req.len);
        if (!decoded.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;
        RespT resp = (*f)(*decoded);
        auto encoded = reaktor::struct_v4::encode<RespT>(resp);
        return reflect_detail::write_encoded_response(encoded, out_resp);
    };
    const uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
    return rffi_register_handler(rt_handle, op_id, trampoline, box);
}

/** C++20/23/26 portable member-function export without heap allocation. */
template <auto MethodPtr, typename ServiceT>
uint32_t export_member(uint64_t rt_handle, ServiceT& impl, std::string_view method_name) {
    const uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
    auto dispatch = []<typename S, typename R, typename A>(R (S::*)(const A&)) {
        return &reflect_detail::member_trampoline_cref<S, A, R, MethodPtr>;
    };
    auto dispatch_val = []<typename S, typename R, typename A>(R (S::*)(A)) {
        return &reflect_detail::member_trampoline_val<S, A, R, MethodPtr>;
    };
    if constexpr (requires { dispatch(MethodPtr); }) {
        return rffi_register_handler(rt_handle, op_id, dispatch(MethodPtr), &impl);
    } else {
        return rffi_register_handler(rt_handle, op_id, dispatch_val(MethodPtr), &impl);
    }
}

#if REAKTOR_HAS_P2996_REFLECTION

/**
 * Registers every public non-static member function of C++26 service `ServiceT`
 * onto `rt_handle` via P2996 static reflection — zero macros, zero boilerplate.
 *
 * Operation IDs match Kotlin `Service` & TypeScript `@reaktor/compiler`:
 * `fnv1a32("${ServiceT::id}@${ServiceT::version}/${method_name}")`.
 */
template <typename ServiceT>
uint32_t export_service(uint64_t rt_handle, ServiceT& impl) {
    constexpr auto ctx = std::meta::access_context::current();
    template for (constexpr auto m : std::define_static_array(std::meta::members_of(^^ServiceT, ctx))) {
        if constexpr (std::meta::is_function(m) &&
                      !std::meta::is_special_member_function(m) &&
                      !std::meta::is_static_member(m) &&
                      !std::meta::is_operator_function(m)) {
            constexpr auto params = std::define_static_array(std::meta::parameters_of(m));
            if constexpr (params.size() == 1) {
                uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, std::meta::identifier_of(m));
                uint32_t rc = rffi_register_handler(
                    rt_handle,
                    op_id,
                    &reflect_detail::trampoline<ServiceT, m>,
                    &impl
                );
                if (rc != RFFI_OK) return rc;
            }
        }
    }
    return RFFI_OK;
}

#endif // REAKTOR_HAS_P2996_REFLECTION

/** Registers a typed server-streaming (or `LiveState` RsDelta) operation for `ServiceT`. */
template <typename ServiceT, typename ReqT, typename OutT, typename HandlerFn>
uint32_t export_server_stream(
    uint64_t rt_handle,
    std::string_view method_name,
    HandlerFn fn,
    bool delta_sync = false
) {
    struct Box { HandlerFn fn; bool delta_sync; };
    auto* box = new Box{std::move(fn), delta_sync};
    auto trampoline = [](void* ctx, rffi_slice_t req, rffi_stream_ctx_t* stream) -> uint32_t {
        auto* b = static_cast<Box*>(ctx);
        auto decoded = reaktor::struct_v4::decode<ReqT>(req.data, req.len);
        if (!decoded.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;
        std::vector<uint8_t> prev;
        bool has_prev = false;
        auto emit_cb = [&](const OutT& item) -> bool {
            auto bytes = reaktor::struct_v4::encode<OutT>(item);
            if (b->delta_sync && has_prev) {
                auto d = reaktor::struct_v4::RsDelta::diff(prev.data(), prev.size(), bytes.data(), bytes.size());
                if (d.has_value()) {
                    auto dbytes = d->encode();
                    prev = std::move(bytes);
                    return rffi_stream_emit(stream, dbytes.data(), static_cast<uint32_t>(dbytes.size()), static_cast<uint8_t>(RFFI_FLAG_RS_DELTA)) != 0;
                }
            }
            prev = bytes;
            has_prev = true;
            return rffi_stream_emit(stream, bytes.data(), static_cast<uint32_t>(bytes.size()), 0) != 0;
        };
        b->fn(*decoded, emit_cb);
        return RFFI_OK;
    };
    uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
    return rffi_register_stream_handler(rt_handle, op_id, RFFI_STREAM_SERVER, trampoline, box);
}

/** Registers a typed client-streaming operation for `ServiceT`. */
template <typename ServiceT, typename InT, typename RespT, typename HandlerFn>
uint32_t export_client_stream(uint64_t rt_handle, std::string_view method_name, HandlerFn fn) {
    auto* box = new HandlerFn(std::move(fn));
    auto trampoline = [](void* ctx, rffi_slice_t, rffi_stream_ctx_t* stream) -> uint32_t {
        auto* f = static_cast<HandlerFn*>(ctx);
        std::vector<InT> items;
        while (true) {
            uint8_t* ptr = nullptr;
            uint32_t len = 0;
            int32_t rc = rffi_stream_recv(stream, &ptr, &len);
            if (rc < 0) return RFFI_ERR_REJECTED;
            if (rc == 0) break;
            auto dec = reaktor::struct_v4::decode<InT>(ptr, len);
            rffi_stream_free_buf(ptr);
            if (!dec.has_value()) return RFFI_ERR_BAD_STRUCT_BLOCK;
            items.push_back(std::move(*dec));
        }
        RespT resp = (*f)(items);
        auto bytes = reaktor::struct_v4::encode<RespT>(resp);
        rffi_stream_answer(stream, RFFI_OK, bytes.data(), static_cast<uint32_t>(bytes.size()));
        return RFFI_OK;
    };
    uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
    return rffi_register_stream_handler(rt_handle, op_id, RFFI_STREAM_CLIENT, trampoline, box);
}

/** Registers a typed bidirectional-streaming operation for `ServiceT`. */
template <typename ServiceT, typename InT, typename OutT, typename HandlerFn>
uint32_t export_bidi_stream(uint64_t rt_handle, std::string_view method_name, HandlerFn fn) {
    auto* box = new HandlerFn(std::move(fn));
    auto trampoline = [](void* ctx, rffi_slice_t, rffi_stream_ctx_t* stream) -> uint32_t {
        auto* f = static_cast<HandlerFn*>(ctx);
        auto recv_next = [&](InT& out) -> bool {
            uint8_t* ptr = nullptr;
            uint32_t len = 0;
            int32_t rc = rffi_stream_recv(stream, &ptr, &len);
            if (rc <= 0) return false;
            auto dec = reaktor::struct_v4::decode<InT>(ptr, len);
            rffi_stream_free_buf(ptr);
            if (!dec.has_value()) return false;
            out = std::move(*dec);
            return true;
        };
        auto emit_cb = [&](const OutT& item) -> bool {
            auto bytes = reaktor::struct_v4::encode<OutT>(item);
            return rffi_stream_emit(stream, bytes.data(), static_cast<uint32_t>(bytes.size()), 0) != 0;
        };
        (*f)(recv_next, emit_cb);
        return RFFI_OK;
    };
    uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
    return rffi_register_stream_handler(rt_handle, op_id, RFFI_STREAM_BIDI, trampoline, box);
}

/**
 * Zero-boilerplate C++26 P2996 typed RPC client over Tier 1 (In-Process), Tier 2 (SHM), or Tier 3 (TCP).
 *
 * Example:
 * ```cpp
 * auto cli = rffi::Client<ScoreService>::over_net(net_client);
 * auto resp = cli.call<^^ScoreService::evaluate>(req);
 * ```
 */
template <typename ServiceT>
class Client {
public:
    enum class Tier : uint8_t { InProc, Shm, Net };

    static Client over_inproc(uint64_t rt_handle) noexcept {
        Client c;
        c.tier_ = Tier::InProc;
        c.rt_ = rt_handle;
        return c;
    }

    static Client over_shm(rffi_shm_channel_t* ch, uint32_t spin_iters = 4096u) noexcept {
        Client c;
        c.tier_ = Tier::Shm;
        c.shm_ = ch;
        c.spin_iters_ = spin_iters;
        return c;
    }

    static Client over_net(rffi_net_client_t* cli) noexcept {
        Client c;
        c.tier_ = Tier::Net;
        c.net_ = cli;
        return c;
    }

    /** C++20/23/26 portable typed unary RPC call over Tier 1/2/3. */
    template <typename ReqT, typename RespT>
    std::optional<RespT> call_op(std::string_view method_name, const ReqT& req, uint32_t resp_cap = 65536u) const {
        const uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
        std::vector<uint8_t> req_bytes = reaktor::struct_v4::encode<ReqT>(req);
        std::vector<uint8_t> resp_buf(resp_cap);

        int32_t n = -static_cast<int32_t>(RFFI_ERR_UNAVAILABLE);
        switch (tier_) {
            case Tier::InProc:
                n = rffi_call_sync_len(rt_, op_id, req_bytes.data(), static_cast<uint32_t>(req_bytes.size()),
                                       resp_buf.data(), static_cast<uint32_t>(resp_buf.size()));
                break;
            case Tier::Shm:
                n = rffi_shm_call(shm_, op_id, req_bytes.data(), static_cast<uint32_t>(req_bytes.size()),
                                  resp_buf.data(), static_cast<uint32_t>(resp_buf.size()), spin_iters_);
                break;
            case Tier::Net:
                n = rffi_net_call(net_, op_id, req_bytes.data(), static_cast<uint32_t>(req_bytes.size()),
                                  resp_buf.data(), static_cast<uint32_t>(resp_buf.size()));
                break;
        }
        if (n < 0) return std::nullopt;
        return reaktor::struct_v4::decode<RespT>(resp_buf.data(), static_cast<size_t>(n));
    }

#if REAKTOR_HAS_P2996_REFLECTION
    template <std::meta::info Method, typename ReqArg>
    auto call(const ReqArg& req, uint32_t resp_cap = 65536u) const
        -> std::optional<typename[:std::meta::return_type_of(Method):]> {
        using RespT = typename[:std::meta::return_type_of(Method):];
        constexpr auto params = std::define_static_array(std::meta::parameters_of(Method));
        using ReqT = typename[:std::meta::remove_cvref(std::meta::type_of(params[0])):];
        return call_op<ReqT, RespT>(std::meta::identifier_of(Method), req, resp_cap);
    }
#endif // REAKTOR_HAS_P2996_REFLECTION

    /** Server streaming & LiveState (automatically applies `RFFI_FLAG_RS_DELTA` patches in-place!). */
    template <typename ReqT, typename OutT, typename Fn>
    int32_t server_stream(std::string_view method_name, const ReqT& req, Fn&& on_item, uint32_t initial_credits = 8u) const {
        if (tier_ != Tier::Net || !net_) return -static_cast<int32_t>(RFFI_ERR_UNAVAILABLE);
        uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
        auto req_bytes = reaktor::struct_v4::encode<ReqT>(req);
        struct Ctx {
            Fn& cb;
            std::vector<uint8_t> last_block;
            bool delta_seen = false;
        } ctx{on_item, {}, false};
        auto trampoline = [](void* p, const uint8_t* data, uint32_t len, uint8_t flags) -> int32_t {
            auto* c = static_cast<Ctx*>(p);
            if ((flags & RFFI_FLAG_RS_DELTA) != 0u) {
                reaktor::struct_v4::RsDelta delta;
                if (!reaktor::struct_v4::RsDelta::decode(data, len, delta).ok()) return 0;
                if (!reaktor::struct_v4::apply_delta_in_place(c->last_block.data(), c->last_block.size(), delta).ok()) return 0;
                c->delta_seen = true;
            } else {
                c->last_block.assign(data, data + len);
            }
            auto decoded = reaktor::struct_v4::decode<OutT>(c->last_block.data(), c->last_block.size());
            if (!decoded.has_value()) return 0;
            return c->cb(*decoded, (flags & RFFI_FLAG_RS_DELTA) != 0u) ? 1 : 0;
        };
        return rffi_net_server_stream(net_, op_id, req_bytes.data(), static_cast<uint32_t>(req_bytes.size()), initial_credits, trampoline, &ctx);
    }

    template <typename InT, typename RespT>
    std::optional<RespT> client_stream(std::string_view method_name, const std::vector<InT>& items, uint32_t resp_cap = 65536u) const {
        if (tier_ != Tier::Net || !net_) return std::nullopt;
        uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
        std::vector<std::vector<uint8_t>> encoded;
        std::vector<const uint8_t*> ptrs;
        std::vector<uint32_t> lens;
        encoded.reserve(items.size());
        ptrs.reserve(items.size());
        lens.reserve(items.size());
        for (const auto& it : items) {
            encoded.push_back(reaktor::struct_v4::encode<InT>(it));
            ptrs.push_back(encoded.back().data());
            lens.push_back(static_cast<uint32_t>(encoded.back().size()));
        }
        std::vector<uint8_t> resp_buf(resp_cap);
        int32_t n = rffi_net_client_stream(net_, op_id, ptrs.data(), lens.data(), static_cast<uint32_t>(items.size()), resp_buf.data(), resp_cap);
        if (n < 0) return std::nullopt;
        return reaktor::struct_v4::decode<RespT>(resp_buf.data(), static_cast<size_t>(n));
    }

    template <typename InT, typename OutT, typename Fn>
    int32_t bidi_stream(std::string_view method_name, const std::vector<InT>& items, Fn&& on_item, uint32_t initial_credits = 8u) const {
        if (tier_ != Tier::Net || !net_) return -static_cast<int32_t>(RFFI_ERR_UNAVAILABLE);
        uint32_t op_id = reflect_detail::compute_op_id(ServiceT::id, ServiceT::version, method_name);
        std::vector<std::vector<uint8_t>> encoded;
        std::vector<const uint8_t*> ptrs;
        std::vector<uint32_t> lens;
        for (const auto& it : items) {
            encoded.push_back(reaktor::struct_v4::encode<InT>(it));
            ptrs.push_back(encoded.back().data());
            lens.push_back(static_cast<uint32_t>(encoded.back().size()));
        }
        auto trampoline = [](void* p, const uint8_t* data, uint32_t len, uint8_t) -> int32_t {
            auto* cb = static_cast<Fn*>(p);
            auto decoded = reaktor::struct_v4::decode<OutT>(data, len);
            if (!decoded.has_value()) return 0;
            return (*cb)(*decoded) ? 1 : 0;
        };
        return rffi_net_bidi_stream(net_, op_id, ptrs.data(), lens.data(), static_cast<uint32_t>(items.size()), initial_credits, trampoline, &on_item);
    }

private:
    Tier tier_ = Tier::InProc;
    uint64_t rt_ = 0;
    rffi_shm_channel_t* shm_ = nullptr;
    rffi_net_client_t* net_ = nullptr;
    uint32_t spin_iters_ = 4096u;
};

} // namespace reaktor::ffi
