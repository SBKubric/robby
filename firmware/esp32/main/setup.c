#include "setup.h"
#include <string.h>

uint8_t setup_read(const uint8_t *body, size_t len, uint8_t key[32])
{
    if (len != SETUP_SIZE || memcmp(body, "RBY2\x02", 5)) return 0;
    uint8_t w = body[5] & 0x7f;
    if (!w) w = SETUP_WINDOW_DEFAULT;
    if (w < SETUP_WINDOW_DEFAULT || w > SETUP_WINDOW_MAX) return 0;
    memcpy(key, body+6, 32);
    return w;
}
