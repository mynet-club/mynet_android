#include <assert.h>
#include "../gnb_android/app/src/main/cpp/handoff_watch.h"

int main(void) {
    handoff_watch watch = 0;
    uint8_t echo[28] = {0x45,0,0,28,0,0,0,0,64,1};
    echo[19] = 5;
    echo[20] = 8;
    handoff_request(&watch, echo, 19);
    assert(!atomic_load(&watch));
    handoff_request(&watch, echo, sizeof echo);
    handoff_request(&watch, echo, sizeof echo);
    uint8_t reply[28] = {0x45,0,0,28,0,0,0,0,64,1};
    reply[15] = 4;
    handoff_delivery(&watch, reply, sizeof reply);
    assert((uint32_t)atomic_load(&watch) == 2);
    echo[19] = 6;
    handoff_request(&watch, echo, sizeof echo);
    reply[15] = 5;
    handoff_delivery(&watch, reply, sizeof reply);
    assert((uint32_t)atomic_load(&watch) == 1);
    reply[15] = 6;
    handoff_delivery(&watch, reply, sizeof reply);
    assert(!atomic_load(&watch));
    handoff_request(&watch, echo, sizeof echo);
    assert((uint32_t)atomic_load(&watch) == 1);
}
