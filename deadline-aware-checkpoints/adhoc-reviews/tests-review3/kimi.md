No findings。

上轮 **blocking** 问题已解决：`core/src/test/java/io/github/monadrome/parallelinscope/CancellationHooksTest.java:462` 记录等待结果，并在 `core/src/test/java/io/github/monadrome/parallelinscope/CancellationHooksTest.java:468` 于 listener 外断言。超时不再被吞掉，后续正常传播也无法掩盖目标变异体。

三处测试在原实现下均能通过、会捕获各自目标变异体，且未发现过度规约。
