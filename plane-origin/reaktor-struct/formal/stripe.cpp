#include "reaktor_struct/shared_block.hpp"
#include <iostream>

using reaktor::struct_v4::SharedBlock;

int main() {
    SharedBlock block(std::vector<uint8_t>(16));
    const auto sample = [&](const char* action) {
        const auto* bytes = block.raw_bytes();
        std::cout << action << ' ' << SharedBlock::atomic_load_u64(bytes)
                  << ' ' << SharedBlock::atomic_load_u64(bytes + 8) << '\n';
    };
    sample("Init");
    block.write_section(0, 16, [&](uint8_t* bytes) {
        sample("WriterBegin");
        SharedBlock::atomic_store_u64(bytes, 1);
        sample("WriterWriteA");
        SharedBlock::atomic_store_u64(bytes + 8, 1);
        sample("WriterWriteB");
    });
    block.read_section(0, 16, [&](const uint8_t*) {
        sample("WriterCommit");
        return true;
    });
}
