#include <emscripten/emscripten.h>
#include <emscripten/heap.h>
#include <malloc.h>
#include <stdint.h>

// Returns two u32 words: allocator bytes in use, then bytes in free chunks.
// The module owns the words and overwrites them on the next call.
EMSCRIPTEN_KEEPALIVE
const uint32_t *get_wasm_allocator_stats(void) {
    static uint32_t result[2];
    const struct mallinfo stats = mallinfo();
    result[0] = stats.uordblks;
    result[1] = stats.fordblks;
    return result;
}

// Returns the configured linear memory limit in bytes.
EMSCRIPTEN_KEEPALIVE
double get_wasm_linear_memory_limit(void) {
    return (double)emscripten_get_heap_max();
}
