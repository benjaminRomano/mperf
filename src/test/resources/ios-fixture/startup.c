#include <stdint.h>

// Exercise sparse offsets in a second Mach-O image while its functions are on the stack.
static const uint8_t weights[256 * 1024] = {1};

__attribute__((noinline, aligned(16384)))
uint64_t fixtureLookup(uint32_t offset) {
    return weights[offset];
}

// Simulate cold code between the two startup functions without exceeding Mach-O's page alignment limit.
__attribute__((used))
static void coldCode(void) {
    __asm__ volatile(".rept 16384\n nop\n .endr");
}

__attribute__((noinline, aligned(16384)))
uint64_t fixtureStartup(void) {
    return fixtureLookup(0) + fixtureLookup(192 * 1024) + fixtureLookup(64 * 1024);
}
