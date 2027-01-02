# Review each mechanism, then the whole change

Use the agreed functional contract, base branch, external guarantees and actual scenarios. The branch under review explains how the implementation works; it cannot justify its own requirements. A matching test introduced by the branch can prove behavior without proving that users need it.

1. **What problem is this trying to solve?** Name the affected actor and the observable failure, not the missing helper or lock.
2. **When does it really happen?** Give the input or sequence, settings and frequency context. Distinguish reproduction, a verified code path and a hypothesis. If unknown, say what would establish it.
3. **What guarantees already exist?** Check callers, the database, supported data formats and other processes. Identify exactly where the existing guarantee ends.
4. **Which responsibility belongs to this layer?** Who owns the decision, who supplies the facts and who enforces the result?
5. **Can we remove it entirely?** Replay the same case without it, including failure, interruption and contention where relevant. Check the wiring as well as the body.
6. **If not, can we reduce it?** Keep the smallest part that prevents the demonstrated failure. Explain why the next simpler version would violate the contract.
7. **Does the name describe the resulting behavior?** Predict the state after success from the name, then compare it with the actual writes and return value.
8. **Where else do we do the same thing differently?** Trace equivalent cases across the agreed scope. Apply the decision consistently or explain which difference in guarantees requires an exception.
9. **Which test demonstrates that we still preserve the contract?** Check observable results, not helper calls or structure. Keep the case that justified the original protection if it still applies. When the contract changes, explain which expectation changed instead of simply deleting a failing test.
10. **Which decision must we document so it is not lost?** Preserve the constraint, reason for the choice and rejected alternative where the next reader will look.

Close the review by stating what disappeared, what must remain and why, which equivalent cases and exceptions were covered, and which independent problems were left out. A review need not produce a rewrite. If no simpler design preserves the contract, keep the current one.
