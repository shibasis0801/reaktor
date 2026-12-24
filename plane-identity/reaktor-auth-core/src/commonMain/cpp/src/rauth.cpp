#include "reaktor/auth/rauth.h"

#include <algorithm>
#include <cstring>
#include <exception>
#include <limits>
#include <optional>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace reaktor::auth {
namespace {

constexpr std::string_view kEverything = "*";
constexpr std::string_view kRead = "read";
constexpr std::string_view kWrite = "write";
constexpr std::string_view kAdmin = "admin";

struct ParsedCapability {
    std::string group;
    std::string action;
    std::vector<std::string> path;
};

size_t whitespace_prefix(std::string_view text) noexcept {
    if (text.empty()) return 0;
    const auto lead = static_cast<unsigned char>(text.front());
    if ((lead >= 9 && lead <= 13) || (lead >= 0x1c && lead <= 0x20)) return 1;
    if (text.starts_with("\xc2\xa0")) return 2;
    const auto rune = text.substr(0, 3);
    if (rune == "\xe1\x9a\x80" || rune == "\xe2\x81\x9f" || rune == "\xe3\x80\x80") return 3;
    if (!rune.starts_with("\xe2\x80") || rune.size() != 3) return 0;
    const auto end = static_cast<unsigned char>(rune.back());
    return (end >= 0x80 && end <= 0x8a) || end == 0xa8 || end == 0xa9 || end == 0xaf ? 3 : 0;
}

std::string_view trim_view(std::string_view text) noexcept {
    while (const auto length = whitespace_prefix(text)) text.remove_prefix(length);
    while (!text.empty()) {
        size_t start = text.size() - 1;
        while (start > 0 && (static_cast<unsigned char>(text[start]) & 0xc0) == 0x80) --start;
        if (whitespace_prefix(text.substr(start)) != text.size() - start) break;
        text.remove_suffix(text.size() - start);
    }
    return text;
}

bool is_blank(const char *text) noexcept {
    if (text == nullptr) return true;
    return trim_view(std::string_view(text)).empty();
}

std::optional<ParsedCapability> parse_capability(std::string_view raw) {
    const auto at_pos = raw.find('@');
    const auto name = trim_view(at_pos == std::string_view::npos ? raw : raw.substr(0, at_pos));
    std::vector<std::string> path;
    if (at_pos != std::string_view::npos) {
        std::string_view rest = raw.substr(at_pos + 1);
        while (!rest.empty()) {
            const auto slash = rest.find('/');
            const auto seg = trim_view(slash == std::string_view::npos ? rest : rest.substr(0, slash));
            if (!seg.empty()) path.emplace_back(seg);
            if (slash == std::string_view::npos) break;
            rest.remove_prefix(slash + 1);
        }
    }
    if (name == kEverything) {
        return ParsedCapability{std::string(kEverything), std::string(kEverything), std::move(path)};
    }
    const auto colon = name.find(':');
    if (colon == std::string_view::npos) return std::nullopt;
    const auto group = trim_view(name.substr(0, colon));
    const auto action = trim_view(name.substr(colon + 1));
    if (group.empty() || action.empty()) return std::nullopt;
    return ParsedCapability{std::string(group), std::string(action), std::move(path)};
}

bool implies_action(std::string_view held, std::string_view required) noexcept {
    if (held == kEverything) return true;
    if (held == kAdmin) return required != kEverything;
    if (held == kWrite) return required == kWrite || required == kRead;
    return held == required;
}

bool capability_implies(const ParsedCapability &held, const ParsedCapability &required) noexcept {
    const bool group_ok = held.group == kEverything || held.group == required.group;
    return group_ok && implies_action(held.action, required.action);
}

bool capability_covers(const ParsedCapability &held, const ParsedCapability &required) noexcept {
    if (!capability_implies(held, required)) return false;
    if (held.path.size() > required.path.size()) return false;
    for (size_t i = 0; i < held.path.size(); ++i) {
        if (held.path[i] != required.path[i]) return false;
    }
    return true;
}

std::string format_capability(const ParsedCapability &cap) {
    std::string result;
    if (cap.group == kEverything && cap.action == kEverything) {
        result = "*";
    } else {
        result = cap.group + ":" + cap.action;
    }
    if (!cap.path.empty()) {
        result.push_back('@');
        for (size_t i = 0; i < cap.path.size(); ++i) {
            if (i > 0) result.push_back('/');
            result += cap.path[i];
        }
    }
    return result;
}

std::optional<ParsedCapability> capability_meet(
    const ParsedCapability &left,
    const ParsedCapability &right
) {
    std::string group;
    if (left.group == kEverything) {
        group = right.group;
    } else if (right.group == kEverything || left.group == right.group) {
        group = left.group;
    } else {
        return std::nullopt;
    }

    std::string action;
    if (implies_action(left.action, right.action)) {
        action = right.action;
    } else if (implies_action(right.action, left.action)) {
        action = left.action;
    } else {
        return std::nullopt;
    }

    const auto &shorter = left.path.size() <= right.path.size() ? left.path : right.path;
    const auto &longer = left.path.size() <= right.path.size() ? right.path : left.path;
    for (size_t i = 0; i < shorter.size(); ++i) {
        if (shorter[i] != longer[i]) return std::nullopt;
    }
    return ParsedCapability{std::move(group), std::move(action), longer};
}

bool is_unbounded_scope(std::string_view scope) {
    const auto parsed = parse_capability(scope);
    return parsed.has_value() &&
           parsed->group == kEverything &&
           parsed->action == kEverything &&
           parsed->path.empty();
}

bool equal_opt(const char *a, const char *b) noexcept {
    if (a == nullptr && b == nullptr) return true;
    if (a == nullptr || b == nullptr) return false;
    return std::strcmp(a, b) == 0;
}

bool scope_dimension_matches(const char *bound, const char *required) noexcept {
    if (bound == nullptr || required == nullptr) return true;
    return std::strcmp(bound, required) == 0;
}

bool resource_identity_matches(
    const rauth_resource_ref &bound,
    const rauth_resource_ref &required
) noexcept {
    if (is_blank(bound.type) || std::strcmp(bound.type, required.type) != 0) return false;
    if (!scope_dimension_matches(bound.app_id, required.app_id)) return false;
    if (!scope_dimension_matches(bound.tenant_id, required.tenant_id)) return false;
    if (!scope_dimension_matches(bound.context_id, required.context_id)) return false;
    if (required.id == nullptr) {
        return bound.id == nullptr || std::strcmp(bound.id, "*") == 0;
    }
    return bound.id != nullptr &&
           (std::strcmp(bound.id, required.id) == 0 || std::strcmp(bound.id, "*") == 0);
}

bool resource_matches_capability_path(
    const char *const *capabilities,
    size_t capability_count,
    const rauth_resource_ref &required
) {
    if (capabilities == nullptr || capability_count == 0) return false;
    const std::string type(required.type);
    const auto wildcard = type + ":*";
    const auto target = required.id == nullptr ? type : type + ":" + required.id;
    for (size_t i = 0; i < capability_count; ++i) {
        if (capabilities[i] == nullptr) continue;
        const auto parsed = parse_capability(capabilities[i]);
        if (!parsed) continue;
        if (std::ranges::any_of(parsed->path, [&](const auto &segment) {
            return segment == target || segment == wildcard;
        })) return true;
    }
    return false;
}

rauth_status write_string_buffer(
    const std::string &text,
    char *out_buf,
    size_t out_cap,
    size_t *out_len
) noexcept {
    if (out_len != nullptr) *out_len = text.size();
    if (out_buf == nullptr) {
        return text.empty() ? RAUTH_OK : RAUTH_ERR_BUFFER_TOO_SMALL;
    }
    if (out_cap < text.size() + 1) return RAUTH_ERR_BUFFER_TOO_SMALL;
    if (!text.empty()) std::memcpy(out_buf, text.data(), text.size());
    out_buf[text.size()] = '\0';
    return RAUTH_OK;
}

struct Scopes {
    std::vector<std::string_view> values;

    bool read(const char *const *input, size_t count) {
        if (input == nullptr && count != 0) return false;
        for (size_t i = 0; i < count; ++i) {
            if (input[i] == nullptr) return false;
            values.emplace_back(input[i]);
        }
        return true;
    }

    bool unbounded() const {
        return std::ranges::any_of(values, is_unbounded_scope);
    }

    std::vector<ParsedCapability> capabilities() const {
        std::vector<ParsedCapability> caps;
        for (const auto scope : values) {
            if (auto cap = parse_capability(scope)) caps.push_back(std::move(*cap));
        }
        return caps;
    }
};

class PackedScopes {
public:
    void add(std::string_view scope) {
        if (!seen_.emplace(scope).second) return;
        buffer_.append(scope);
        buffer_.push_back('\0');
    }

    rauth_status write(char *output, size_t capacity, size_t *length) const noexcept {
        if (length != nullptr) *length = buffer_.size();
        if (buffer_.empty()) return RAUTH_OK;
        if (output == nullptr || capacity < buffer_.size()) return RAUTH_ERR_BUFFER_TOO_SMALL;
        std::memcpy(output, buffer_.data(), buffer_.size());
        return RAUTH_OK;
    }

private:
    std::unordered_set<std::string> seen_;
    std::string buffer_;
};

PackedScopes narrow_scopes(const Scopes &left, const Scopes &right) {
    PackedScopes result;
    if (left.unbounded() || right.unbounded()) {
        const auto &bounded = left.unbounded() ? right : left;
        for (const auto scope : bounded.values) result.add(scope);
        return result;
    }

    const std::unordered_set<std::string_view> right_set(right.values.begin(), right.values.end());
    for (const auto scope : left.values) {
        if (right_set.contains(scope)) result.add(scope);
    }
    const auto right_caps = right.capabilities();
    for (const auto &lc : left.capabilities()) {
        for (const auto &rc : right_caps) {
            if (auto meet = capability_meet(lc, rc)) result.add(format_capability(*meet));
        }
    }
    return result;
}

using Membership = rauth_fga_verdict;

uint64_t target_key(uint32_t target, uint32_t relation) noexcept {
    return (static_cast<uint64_t>(target) << 32) | relation;
}

Membership invert(Membership result) noexcept {
    if (result == RAUTH_FGA_ALLOWED) return RAUTH_FGA_DENIED;
    if (result == RAUTH_FGA_DENIED) return RAUTH_FGA_ALLOWED;
    return result;
}

Membership either(Membership left, Membership right) noexcept {
    if (right == RAUTH_FGA_ALLOWED || right == RAUTH_FGA_DEPTH_EXCEEDED) return right;
    return left == RAUTH_FGA_DENIED ? right : left;
}

bool decisive_union(Membership result) noexcept {
    return result == RAUTH_FGA_ALLOWED || result == RAUTH_FGA_DEPTH_EXCEEDED;
}

struct FgaSubject {
    uint32_t object;
    uint32_t type;
};

class FgaEvaluator {
public:
    void index_rules(const rauth_fga_rule *rules, size_t count) {
        for (size_t i = 0; i < count; ++i) rules_[rules[i].relation] = &rules[i];
    }

    void index_tuples(const rauth_fga_tuple *tuples, size_t count) {
        for (size_t i = 0; i < count; ++i) {
            const auto &tuple = tuples[i];
            tuples_[target_key(tuple.target_obj, tuple.relation)].push_back(&tuple);
        }
    }

    FgaEvaluator(FgaSubject subject, int32_t max_depth)
        : subject_(subject),
          max_depth_(max_depth <= 0 ? RAUTH_DEFAULT_FGA_MAX_DEPTH
                                    : std::min(static_cast<uint32_t>(max_depth), RAUTH_MAX_FGA_DEPTH)),
          settled_(max_depth_ + 1) {}

    Membership resolve(uint32_t target, uint32_t relation, uint32_t depth) {
        if (depth > max_depth_) return RAUTH_FGA_DEPTH_EXCEEDED;
        const auto key = target_key(target, relation);
        auto &settled = settled_[depth];
        if (const auto it = settled.find(key); it != settled.end()) return it->second;
        const auto rule = rules_.find(relation);
        if (rule == rules_.end()) return RAUTH_FGA_UNDEFINED;
        if (!active_.insert(key).second) return RAUTH_FGA_CYCLE;
        const auto result = evaluate(*rule->second, target, depth + 1);
        active_.erase(key);
        if (result == RAUTH_FGA_ALLOWED || result == RAUTH_FGA_DENIED) settled[key] = result;
        return result;
    }

private:
    Membership evaluate(const rauth_fga_rule &rule, uint32_t target, uint32_t next_depth) {
        switch (rule.kind) {
            case RAUTH_FGA_REWRITE_DIRECT: return direct(target, rule.relation, next_depth);
            case RAUTH_FGA_REWRITE_COMPUTED: return resolve(target, rule.arg_a, next_depth);
            case RAUTH_FGA_REWRITE_FROM: return inherited(target, rule, next_depth);
            case RAUTH_FGA_REWRITE_UNION: {
                const auto left = resolve(target, rule.arg_a, next_depth);
                return decisive_union(left) ? left : either(left, resolve(target, rule.arg_b, next_depth));
            }
            case RAUTH_FGA_REWRITE_INTERSECTION:
            case RAUTH_FGA_REWRITE_EXCLUSION:
                return intersect(target, rule, next_depth);
            default: return RAUTH_FGA_UNDEFINED;
        }
    }

    Membership intersect(uint32_t target, const rauth_fga_rule &rule, uint32_t next_depth) {
        const auto left = resolve(target, rule.arg_a, next_depth);
        if (left == RAUTH_FGA_DENIED || left == RAUTH_FGA_DEPTH_EXCEEDED) return left;
        const auto child = resolve(target, rule.arg_b, next_depth);
        const auto right = rule.kind == RAUTH_FGA_REWRITE_EXCLUSION ? invert(child) : child;
        if (right == RAUTH_FGA_DENIED || right == RAUTH_FGA_DEPTH_EXCEEDED) return right;
        return left == RAUTH_FGA_ALLOWED ? right : left;
    }

    using TupleBucket = std::vector<const rauth_fga_tuple *>;

    const TupleBucket &matching(uint32_t target, uint32_t relation) const {
        static const TupleBucket empty;
        const auto it = tuples_.find(target_key(target, relation));
        return it == tuples_.end() ? empty : it->second;
    }

    bool matches_subject(const rauth_fga_tuple &tuple) const noexcept {
        if (tuple.subject_type != subject_.type) return false;
        return tuple.subject_kind == RAUTH_FGA_SUBJECT_WILDCARD ||
               (tuple.subject_kind == RAUTH_FGA_SUBJECT_OBJECT && tuple.subject_obj == subject_.object);
    }

    Membership direct(uint32_t target, uint32_t relation, uint32_t next_depth) {
        const auto &bucket = matching(target, relation);
        if (std::ranges::any_of(bucket, [&](auto tuple) { return matches_subject(*tuple); })) {
            return RAUTH_FGA_ALLOWED;
        }
        return any_match(bucket, RAUTH_FGA_SUBJECT_USERSET, [&](const auto &tuple) {
            return resolve(tuple.subject_obj, tuple.subject_relation, next_depth);
        });
    }

    Membership inherited(uint32_t target, const rauth_fga_rule &rule, uint32_t next_depth) {
        return any_match(matching(target, rule.arg_a), RAUTH_FGA_SUBJECT_OBJECT, [&](const auto &tuple) {
            return resolve(tuple.subject_obj, rule.arg_b, next_depth);
        });
    }

    template<typename Evaluate>
    Membership any_match(const TupleBucket &bucket, uint32_t kind, Evaluate evaluate_tuple) {
        auto result = RAUTH_FGA_DENIED;
        for (const auto *tuple : bucket) {
            if (tuple->subject_kind != kind) continue;
            result = either(result, evaluate_tuple(*tuple));
            if (decisive_union(result)) break;
        }
        return result;
    }

    FgaSubject subject_;
    uint32_t max_depth_;
    std::unordered_map<uint32_t, const rauth_fga_rule *> rules_;
    std::unordered_map<uint64_t, TupleBucket> tuples_;
    std::vector<std::unordered_map<uint64_t, Membership>> settled_;
    std::unordered_set<uint64_t> active_;
};

uint32_t delegation_denial(const rauth_delegation_check &request) noexcept {
    if (request.subject_kind >= RAUTH_PRINCIPAL_COUNT || request.actor_kind >= RAUTH_PRINCIPAL_COUNT) {
        return RAUTH_DENY_PRINCIPAL_KIND;
    }
    if (!request.audience_matched) return RAUTH_DENY_AUDIENCE_MISMATCH;
    if (request.prior_depth >= RAUTH_MAX_DELEGATION_DEPTH) return RAUTH_DENY_DELEGATION_DEPTH;
    if (request.has_may_act) {
        if (request.may_act_max_depth < 0) return RAUTH_DENY_MAY_ACT;
        if (request.may_act_max_depth > 0 &&
            request.prior_depth + 1 > static_cast<uint32_t>(request.may_act_max_depth)) {
            return RAUTH_DENY_DELEGATION_DEPTH;
        }
        if (!request.may_act_allowed) return RAUTH_DENY_MAY_ACT;
    }
    if (request.requested_ttl_ms <= 0 || request.parent_exp_ms <= request.now_ms) return RAUTH_DENY_EXPIRY_EXCEEDED;
    return RAUTH_DENY_NONE;
}


}  // namespace
}  // namespace reaktor::auth

using namespace reaktor::auth;

extern "C" {

uint32_t rauth_abi_version(void) noexcept { return RAUTH_ABI_VERSION; }

uint64_t rauth_spec_fingerprint(void) noexcept { return RAUTH_SPEC_FINGERPRINT; }

rauth_status rauth_capability_covers(
    const char *held,
    const char *required,
    uint32_t *covered
) noexcept try {
    if (held == nullptr || required == nullptr || covered == nullptr) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    const auto parsed_held = parse_capability(held);
    const auto parsed_req = parse_capability(required);
    if (!parsed_held.has_value() || !parsed_req.has_value()) {
        *covered = 0u;
        return RAUTH_OK;
    }
    *covered = capability_covers(*parsed_held, *parsed_req) ? 1u : 0u;
    return RAUTH_OK;
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

rauth_status rauth_capability_meet(
    const char *left,
    const char *right,
    char *out_buf,
    size_t out_cap,
    size_t *out_len,
    uint32_t *has_meet
) noexcept try {
    if (left == nullptr || right == nullptr || has_meet == nullptr) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    const auto parsed_left = parse_capability(left);
    const auto parsed_right = parse_capability(right);
    if (!parsed_left.has_value() || !parsed_right.has_value()) {
        *has_meet = 0u;
        if (out_len != nullptr) *out_len = 0u;
        return RAUTH_OK;
    }
    const auto met = capability_meet(*parsed_left, *parsed_right);
    if (!met.has_value()) {
        *has_meet = 0u;
        if (out_len != nullptr) *out_len = 0u;
        return RAUTH_OK;
    }
    *has_meet = 1u;
    return write_string_buffer(format_capability(*met), out_buf, out_cap, out_len);
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

rauth_status rauth_ceiling_covers(
    const char *const *scopes,
    size_t scope_count,
    const char *permission,
    uint32_t *covered
) noexcept try {
    if ((scopes == nullptr && scope_count > 0) || permission == nullptr || covered == nullptr) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    const std::string_view perm_view(permission);
    for (size_t i = 0; i < scope_count; ++i) {
        if (scopes[i] == nullptr) return RAUTH_ERR_INVALID_ARGUMENT;
        const std::string_view scope_view(scopes[i]);
        if (is_unbounded_scope(scope_view) || scope_view == perm_view) {
            *covered = 1u;
            return RAUTH_OK;
        }
    }
    const auto wanted = parse_capability(perm_view);
    if (wanted.has_value()) {
        for (size_t i = 0; i < scope_count; ++i) {
            const auto held = parse_capability(scopes[i]);
            if (held.has_value() && capability_covers(*held, *wanted)) {
                *covered = 1u;
                return RAUTH_OK;
            }
        }
    }
    *covered = 0u;
    return RAUTH_OK;
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

rauth_status rauth_ceiling_narrow(
    const char *const *left_scopes,
    size_t left_count,
    const char *const *right_scopes,
    size_t right_count,
    char *out_buf,
    size_t out_cap,
    size_t *out_len
) noexcept try {
    Scopes left;
    Scopes right;
    if (!left.read(left_scopes, left_count) || !right.read(right_scopes, right_count)) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    return narrow_scopes(left, right).write(out_buf, out_cap, out_len);
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

rauth_status rauth_resource_matches(
    const rauth_resource_ref *bound_list,
    size_t bound_count,
    const char *const *capabilities,
    size_t capability_count,
    const char *ctx_app_id,
    const char *ctx_tenant_id,
    const char *ctx_context_id,
    const rauth_resource_ref *required,
    uint32_t *matched
) noexcept try {
    if ((bound_list == nullptr && bound_count > 0) ||
        (capabilities == nullptr && capability_count > 0) ||
        required == nullptr ||
        matched == nullptr) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    if (is_blank(required->type)) {
        *matched = 0u;
        return RAUTH_OK;
    }
    if (required->app_id != nullptr && !equal_opt(required->app_id, ctx_app_id)) {
        *matched = 0u;
        return RAUTH_OK;
    }
    if (required->tenant_id != nullptr && !equal_opt(required->tenant_id, ctx_tenant_id)) {
        *matched = 0u;
        return RAUTH_OK;
    }
    if (required->context_id != nullptr && !equal_opt(required->context_id, ctx_context_id)) {
        *matched = 0u;
        return RAUTH_OK;
    }
    if (bound_count > 0) {
        for (size_t i = 0; i < bound_count; ++i) {
            if (resource_identity_matches(bound_list[i], *required)) {
                *matched = 1u;
                return RAUTH_OK;
            }
        }
        *matched = 0u;
        return RAUTH_OK;
    }
    *matched = resource_matches_capability_path(capabilities, capability_count, *required) ? 1u : 0u;
    return RAUTH_OK;
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

rauth_status rauth_check_delegation(
    const rauth_delegation_check *request,
    rauth_delegation_result *result
) noexcept {
    if (request == nullptr || result == nullptr) return RAUTH_ERR_INVALID_ARGUMENT;
    *result = {};
    result->deny_reason = delegation_denial(*request);
    if (result->deny_reason != RAUTH_DENY_NONE) return RAUTH_OK;

    const auto ttl = request->requested_ttl_ms;
    const auto largest = std::numeric_limits<int64_t>::max();
    const auto desired = request->now_ms > largest - ttl ? largest : request->now_ms + ttl;
    result->allowed = 1u;
    result->next_depth = request->prior_depth + 1u;
    result->effective_exp_ms = std::min(desired, request->parent_exp_ms);
    return RAUTH_OK;
}

rauth_status rauth_fga_check(
    const rauth_fga_rule *rules,
    size_t rule_count,
    const rauth_fga_tuple *tuples,
    size_t tuple_count,
    uint32_t target_obj,
    uint32_t relation,
    uint32_t subject_obj,
    uint32_t subject_type,
    int32_t max_depth,
    uint32_t *verdict
) noexcept try {
    if ((rules == nullptr && rule_count > 0) ||
        (tuples == nullptr && tuple_count > 0) ||
        verdict == nullptr) {
        return RAUTH_ERR_INVALID_ARGUMENT;
    }
    FgaEvaluator evaluator({subject_obj, subject_type}, max_depth);
    evaluator.index_rules(rules, rule_count);
    evaluator.index_tuples(tuples, tuple_count);
    *verdict = evaluator.resolve(target_obj, relation, 0);
    return RAUTH_OK;
} catch (const std::exception &) {
    return RAUTH_ERR_INTERNAL;
}

}  // extern "C"
