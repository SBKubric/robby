#include "policy.h"
#include "trace.h"

void policy_link(call_policy_t *p)
{
#ifdef CONFIG_ROBBY_TRACE
    enum call_state old = p->state;
#endif
    *p = (call_policy_t){ .state = CALL_UNKNOWN, .serial = p->serial };
#ifdef CONFIG_ROBBY_TRACE
    if (old != p->state) TRACE(policy, old, p->state, p->token);
#endif
}

static void revoke(call_policy_t *p)
{
    p->idle_seen = false;
    p->checked_sid = p->owner = p->answer_by = 0;
    p->token = 0;
    p->idx = 0;
}

void policy_state(call_policy_t *p, enum call_state state)
{
    enum call_state old = p->state;
    if (state == old) return;
    p->state = state;
    switch (state) {
    case CALL_IDLE:
        revoke(p);
        p->attempted = p->hung = false;
        p->idle_seen = true;
        break;
    case CALL_RING:
        if (old == CALL_IDLE && p->idle_seen && p->serial < UINT32_MAX) {
            p->token = ++p->serial;
            p->idle_seen = false;
        } else revoke(p);
        break;
    case CALL_ANSWER_TRANSITION:
        if (old != CALL_RING || !p->attempted) revoke(p);
        break;
    case CALL_ACTIVE:
        if ((old != CALL_RING && old != CALL_ANSWER_TRANSITION) || !p->attempted) revoke(p);
        break;
    default:
        revoke(p);
        break;
    }
    TRACE(policy, old, p->state, p->token);
}

bool policy_check(call_policy_t *p, uint64_t sid, uint32_t token, int idx, uint64_t now)
{
    if (!sid || sid <= p->high_sid || p->checked_sid || !token || p->token != token ||
        p->state != CALL_RING || p->attempted || idx <= 0) return false;
    p->high_sid = p->checked_sid = sid;
    p->idx = idx;
    p->answer_by = now + 2000;
    return true;
}

bool policy_can_answer(const call_policy_t *p, uint64_t sid, uint32_t token, int idx, uint64_t now)
{
    return sid && p->checked_sid == sid && token && p->token == token && p->state == CALL_RING &&
           !p->attempted && now < p->answer_by && idx > 0 && p->idx == idx;
}

bool policy_answer(call_policy_t *p, uint64_t sid, uint32_t token, uint64_t now)
{
    if (!policy_can_answer(p, sid, token, p->idx, now)) return false;
    p->attempted = true;
    return true;
}

bool policy_own(call_policy_t *p, uint64_t sid, int idx)
{
    if (!sid || sid != p->checked_sid || !p->token || !p->attempted || p->owner ||
        idx != p->idx || p->state != CALL_ACTIVE) return false;
    p->owner = sid;
    return true;
}

bool policy_can_end(const call_policy_t *p, uint64_t sid, uint32_t token, int idx)
{
    return sid && sid == p->owner && token && token == p->token && !p->hung &&
           idx == p->idx && p->state == CALL_ACTIVE;
}
