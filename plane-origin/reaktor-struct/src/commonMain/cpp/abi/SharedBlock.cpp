#include "reaktor_struct/shared_block.hpp"

#include <algorithm>

namespace reaktor::struct_v4 {

SharedBlock::SharedBlock(std::vector<uint8_t> initial_bytes)
    : bytes_(std::move(initial_bytes)),
      stripe_count_(std::max<size_t>(1, (bytes_.size() + spec::SEQLOCK_STRIPE_BYTES - 1) / spec::SEQLOCK_STRIPE_BYTES)),
      stripes_(std::make_unique<StripeSlot[]>(stripe_count_)) {}

} // namespace reaktor::struct_v4
