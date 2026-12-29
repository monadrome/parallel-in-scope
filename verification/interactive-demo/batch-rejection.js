// Run this DevTools snippet on both interactive-demo.html and failure-simulator.html.
// Reject the second handoff, either initially or when a window of one refills.
(() => {
  const byId = id => document.getElementById(id);
  const rejection = "SUBMISSION_REJECTED";
  const aborted = "ABORTED_BY_FAIL_FAST";

  function batch(policy, width) {
    const control = name => byId("b-" + name);
    control("n").value = 6;
    control("n").dispatchEvent(new Event("input"));
    control("par-default").checked = false;
    control("par").value = width;
    control("join").value = policy;
    control("fail").value = 1;
    control("fail-kind").value = "reject";
    control("combine").value = "ok";
    control("timeout").value = 30;
    control("stuck").checked = false;
    control("reset").click();
    for (let tick = 0; tick < 40 && !control("step").disabled; tick++) control("step").click();
    if (!control("step").disabled) throw new Error("Batch did not return");
    return [...control("lane").children].map(chip => chip.querySelector("span").textContent);
  }

  function services(policy, width) {
    byId("preset").value = "reject";
    byId("preset").dispatchEvent(new Event("change"));
    byId("settings").elements.join.value = policy;
    byId("parallel").value = width;
    byId("settings").dispatchEvent(new Event("input"));
    byId("results").click();
    return [...document.querySelectorAll("#content .event span")].map(row => row.textContent.toUpperCase());
  }

  const demo = !!byId("b-lane");
  for (const policy of ["AWAIT_ALL", "FAIL_FAST"]) {
    for (const width of [3, 1]) {
      const actual = demo ? batch(policy, width) : services(policy, width);
      const first = width === 1 || policy === "AWAIT_ALL" ? "SUCCESS" : aborted;
      const expected = [first, rejection, rejection, rejection, rejection, rejection];
      if (demo) expected.push(aborted); // The all-success combine cannot run.
      if (actual.length !== expected.length || expected.some((value, i) => !actual[i].includes(value))) {
        throw new Error(policy + " width " + width + " expected " + expected + ", saw " + actual);
      }
    }
  }
  return "All four batch rejection scenarios passed";
})();
