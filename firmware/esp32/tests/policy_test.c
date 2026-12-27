#include <assert.h>
#include <stdio.h>
#include "policy.h"

int main(void)
{
    call_policy_t p = {0};
    policy_link(&p);
    policy_state(&p, CALL_RING);
    assert(!p.token);
    policy_state(&p, CALL_IDLE);
    policy_state(&p, CALL_RING);
    uint32_t first = p.token;
    assert(first);
    assert(!policy_check(&p, 1, first + 1, 3, 10));
    assert(policy_check(&p, 1, first, 3, 10));
    assert(!policy_can_answer(&p, 1, first, 4, 20));
    assert(policy_can_answer(&p, 1, first, 3, 20));
    assert(!policy_answer(&p, 2, first, 20));
    assert(!policy_answer(&p, 1, first, 2010));
    assert(!policy_check(&p, 2, first, 3, 2200));
    policy_state(&p, CALL_IDLE);
    policy_state(&p, CALL_RING);
    assert(p.token && p.token != first);
    assert(policy_check(&p, 2, p.token, 1, 5000));
    assert(policy_answer(&p, 2, p.token, 5010));
    assert(!policy_answer(&p, 2, p.token, 5020));
    policy_state(&p, CALL_ANSWER_TRANSITION);
    policy_state(&p, CALL_ACTIVE);
    assert(!policy_own(&p, 3, 2));
    assert(policy_own(&p, 2, 1));
    assert(policy_can_end(&p, 2, p.token, 1));
    policy_state(&p, CALL_AMBIGUOUS);
    policy_state(&p, CALL_ACTIVE);
    assert(!policy_can_end(&p, 2, p.token, 1));
    uint32_t previous = p.token;
    policy_link(&p);
    policy_state(&p, CALL_RING);
    assert(!p.token && !p.owner);
    policy_state(&p, CALL_IDLE);
    policy_state(&p, CALL_RING);
    assert(p.token && p.token != previous);
    puts("Call binding, deadline, and revocation passed");
}
