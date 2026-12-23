// Open docs/en/interactive-demo.html and run this as a browser DevTools snippet.
// The same adopted source either fails at 600 ms or is cancelled directly at 0 ms.
(() => {
  const control = name => document.getElementById("g-" + name);
  control("adopt").checked = true;
  control("adopt").dispatchEvent(new Event("change"));
  control("combine").checked = true;
  control("timeout").checked = false;

  function check(policy, direct, user, account, combine) {
    control("join").value = policy;
    control("fail").value = direct ? "none" : "orders";
    control("reset").click();
    if (direct) control("cancel-adopted").click();

    // Allow 25 manual ticks for the 2 s deadline and cleanup. Never wait on a timer.
    for (let step = 0; step < 25 && !control("step").disabled; step++) {
      control("step").click();
    }
    const expect = (label, actual, expected) => {
      if (!actual?.includes(expected)) {
        const event = direct ? "cancellation" : "failure";
        throw new Error(policy + " " + event + " " + label + " expected " + expected + ", saw " + actual);
      }
    };
    const members = Object.fromEntries([...control("lane").children].map(chip =>
      [chip.querySelector("b").textContent.split(" ")[0], chip.querySelector("span").textContent]));
    expect("user", members.user, user);
    expect("account", members.account, account);
    expect("orders", members.orders, direct ? "CANCELLED_BY_CALLER" : "USER_CODE_FAILURE");

    const result = Object.fromEntries([...control("result").rows].map(row =>
      [row.cells[0].textContent, row.cells[1].textContent]));
    expect("scope", result["termination()"], direct ? 'CANCELLED_BY_MEMBER (source: member "orders")' : 'FAILED failedTask() = "orders"');
    expect("combine", result["terminalResult()"], combine);
  }

  const parent = "CANCELLED_BY_PARENT_SCOPE";
  const aborted = "ABORTED_BY_FAIL_FAST";
  check("FAIL_FAST", true, parent, parent, parent);
  check("AWAIT_ALL", true, "SUCCESS", "SUCCESS", aborted);
  check("FAIL_FAST", false, "SUCCESS", aborted, aborted);
  check("AWAIT_ALL", false, "SUCCESS", "SUCCESS", aborted);
  return "All four group cancellation scenarios passed";
})();
