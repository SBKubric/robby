#pragma once
#include <stdbool.h>
#include <stdint.h>

enum call_state { CALL_IDLE, CALL_RING, CALL_ACTIVE, CALL_AMBIGUOUS, CALL_OUTGOING,
                  CALL_UNKNOWN, CALL_ANSWER_TRANSITION };
typedef struct {
    enum call_state state;
    bool idle_seen, attempted, hung;
    uint32_t token, serial;
    uint64_t checked_sid, owner, high_sid, answer_by;
    int idx;
} call_policy_t;

void policy_link(call_policy_t *p);
void policy_state(call_policy_t *p, enum call_state state);
bool policy_check(call_policy_t *p, uint64_t sid, uint32_t token, int idx, uint64_t now);
bool policy_can_answer(const call_policy_t *p, uint64_t sid, uint32_t token, int idx, uint64_t now);
bool policy_answer(call_policy_t *p, uint64_t sid, uint32_t token, uint64_t now);
bool policy_own(call_policy_t *p, uint64_t sid, int idx);
bool policy_can_end(const call_policy_t *p, uint64_t sid, uint32_t token, int idx);
