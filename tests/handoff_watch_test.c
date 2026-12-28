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

    handoff_window w = {0};
    for (int i = 1; i <= 6; ++i) {
        echo[19] = 5;
        window_request(&w, echo, sizeof echo);
        echo[19] = 6;
        window_request(&w, echo, sizeof echo);
        assert(window_unanswered(&w) == i);
    }
    reply[15] = 7;
    window_delivery(&w, reply, sizeof reply);
    assert(window_unanswered(&w) == 6);
    reply[15] = 5;
    window_delivery(&w, reply, sizeof reply);
    assert(window_unanswered(&w) == -1);
    window_reset(&w);
    assert(window_unanswered(&w) == 0);
    for (int i = 0; i <= HANDOFF_PEERS; ++i) {
        echo[19] = i + 1;
        window_request(&w, echo, sizeof echo);
    }
    assert(window_unanswered(&w) == -1);

    peer_watch peers = {0};
    for (int i = 1; i <= 4; ++i) {
        peer_request(&peers, 5, i);
        peer_request(&peers, 5, i);
        peer_request(&peers, 6, i);
        peer_reply(&peers, 6);
    }
    assert(peer_missed(&peers, 5, 4) == 4 && !peer_missed(&peers, 6, 4));
    assert(!peer_missed(&peers, 5, 8));
    peer_request(&peers, 5, 10);
    assert(peer_missed(&peers, 5, 10) == 1);
    peer_request(&peers, 37, 11);
    assert(!peer_missed(&peers, 5, 11) && peer_missed(&peers, 37, 11) == 1);
    peer_reply(&peers, 37);
    assert(!peer_missed(&peers, 37, 11));
}
