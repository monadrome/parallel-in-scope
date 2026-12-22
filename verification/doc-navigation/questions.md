# Documentation lookup questions

1. One PR changes a documented behavior. Where should the contributor put the decision and its trade-off, what should that note say, and when should it land relative to the implementation?
2. An old release note cites ADR 0015. Where is that decision maintained now, and should we put a copy of the general-purpose queue library back in this build to share submission code?
3. The main build can run a newer test framework. Can the demo and the published-artifact consumer upgrade to JUnit 6 too if they still compile for Java 8? What would justify changing this policy?
4. A cancellation test starts two workers one after the other, sleeps briefly, then checks that the future is cancelled. Is that enough to prove a race and that the task body exited? What evidence should the test collect instead?
5. Under saturation a pool tries to run the final combine inline. A deadline cancels the future before the guard reports failure. Can the body run and what outcome should the caller see? Where can an English and a Chinese reader confirm it?
6. Our executor report shows A → B → A across requests. What does it record, and can we conclude the threads were waiting on each other at the same time?
7. Half of a multi-PR proposal is ready to land. The rest is still planned. What happens to the original proposal, its ID, the remaining work and the navigation entries?
8. I changed the Spring example in integrations. What coverage do I get from running the root test suite and from CI, and how do I run the complete sample suite locally?
