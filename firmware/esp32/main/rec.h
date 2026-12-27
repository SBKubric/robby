#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define REC_HEADER 4
#define REC_MARKER 0xa5

typedef bool (*rec_check_t)(uint8_t type, uint16_t len);
typedef enum { REC_MORE, REC_RECORD, REC_ERROR } rec_result_t;
typedef struct { uint8_t type; uint16_t len; const uint8_t *body; } rec_view_t;
typedef struct {
    rec_check_t check;
    uint8_t *body;
    size_t capacity;
    uint16_t used, len;
    uint8_t header[REC_HEADER], have;
    bool failed;
} rec_reader_t;

// Consume up to one record. The view borrows the caller's scratch until the
// next feed. Validate types/lengths via check; an error sticks until reset.
rec_result_t rec_feed(rec_reader_t *r, const uint8_t **data, size_t *size, rec_view_t *view);
void rec_reset(rec_reader_t *r);
size_t rec_put(uint8_t *out, size_t capacity, uint8_t type, const uint8_t *body, uint16_t len);
uint16_t rec_u16(const uint8_t *p);
uint32_t rec_u32(const uint8_t *p);
void rec_put_u16(uint8_t *p, uint16_t v);
void rec_put_u32(uint8_t *p, uint32_t v);
