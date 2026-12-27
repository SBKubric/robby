#include "rec.h"
#include <string.h>

uint16_t rec_u16(const uint8_t *p) { return ((uint16_t)p[0] << 8) | p[1]; }
uint32_t rec_u32(const uint8_t *p) { return ((uint32_t)rec_u16(p) << 16) | rec_u16(p+2); }
void rec_put_u16(uint8_t *p, uint16_t v) { p[0] = v >> 8; p[1] = v; }
void rec_put_u32(uint8_t *p, uint32_t v) { rec_put_u16(p, v >> 16); rec_put_u16(p+2, v); }

void rec_reset(rec_reader_t *r) { r->have = r->used = r->len = 0; r->failed = false; }

rec_result_t rec_feed(rec_reader_t *r, const uint8_t **data, size_t *size, rec_view_t *view)
{
    if (r->failed) return REC_ERROR;
    while (r->have < REC_HEADER && *size) {
        uint8_t b = *(*data)++;
        --*size;
        if (!r->have && b != REC_MARKER) goto error;
        r->header[r->have++] = b;
        if (r->have == REC_HEADER) {
            r->len = rec_u16(r->header+2);
            if (r->len > r->capacity || !r->check(r->header[1], r->len)) goto error;
        }
    }
    if (r->have < REC_HEADER) return REC_MORE;
    size_t n = r->len - r->used;
    if (n > *size) n = *size;
    if (n) {
        memcpy(r->body + r->used, *data, n);
        r->used += n;
        *data += n;
        *size -= n;
    }
    if (r->used != r->len) return REC_MORE;
    *view = (rec_view_t){r->header[1], r->len, r->body};
    rec_reset(r);
    return REC_RECORD;
error:
    r->failed = true;
    return REC_ERROR;
}

size_t rec_put(uint8_t *out, size_t capacity, uint8_t type, const uint8_t *body, uint16_t len)
{
    if (capacity < (size_t)REC_HEADER + len) return 0;
    if (len) memmove(out+REC_HEADER, body, len);
    out[0] = REC_MARKER;
    out[1] = type;
    rec_put_u16(out+2, len);
    return REC_HEADER + len;
}
