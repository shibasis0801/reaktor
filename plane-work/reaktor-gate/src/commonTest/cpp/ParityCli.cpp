#include "reaktor/gate/rgate.h"

#include <cstdint>
#include <iostream>

static rgate_status evaluate(char command, std::uint32_t &output) {
    std::uint32_t first{}, second{};
    if (!(std::cin >> first >> second)) return RGATE_INVALID_ARGUMENT;
    switch (command) {
        case 'c': return rgate_covers(first, second, &output);
        case 'a': return rgate_approval_step(first, second, &output);
        case 'd': {
            std::uint32_t production{}, proof{}, verified{};
            rgate_seat_policy policy{first, 0, 0, 0};
            if (!(std::cin >> production >> proof >> verified >> policy.allow >> policy.ask >> policy.prohibited)) {
                return RGATE_INVALID_ARGUMENT;
            }
            return rgate_decide(&policy, second, production, proof, verified, &output);
        }
        default: return RGATE_INVALID_ARGUMENT;
    }
}

int main() {
    char command{};
    while (std::cin >> command) {
        std::uint32_t output{};
        const auto status = evaluate(command, output);
        if (status == RGATE_INVALID_ARGUMENT) return 1;
        std::cout.put(static_cast<char>(status == RGATE_NO_TRANSITION ? 255u : output));
    }
    return std::cin.eof() && std::cout.good() ? 0 : 1;
}
