#include <assert.h>
#include "../gnb_android/app/src/main/cpp/peer_link.h"

int main(void) {
    assert(peer_link(100, 0, 0, 0, 0) == LINK_DOWN);
    assert(peer_link(100, 25, 0, 0, 0) == LINK_V4);
    assert(peer_link(100, 24, 0, 24, 0) == LINK_DOWN);
    assert(peer_link(100, 80, 85, 85, 0) == LINK_V6);
    assert(peer_link(100, 80, 85, 86, 0) == LINK_RELAY);
    assert(peer_link(100, 0, 0, 0, 90) == LINK_RELAY);
    assert(peer_link(100, 101, 0, 0, 102) == LINK_DOWN);
}
