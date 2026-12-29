// Run on interactive-demo.html. cancelOn decides the scope, which cancels its tasks.
(() => {
  const byId = id => document.getElementById(id);
  function expect(element, reason) {
    if (!element?.textContent.includes(reason)) {
      throw new Error("Expected " + reason + ", saw " + element?.textContent);
    }
  }
  const parent = "CANCELLED_BY_PARENT_SCOPE";
  byId("b-fail").value = "-1";
  byId("b-combine").value = "ok";
  for (const started of [false, true]) {
    byId("b-reset").click();
    if (started) byId("b-step").click();
    byId("b-cancel").click();
    for (let tick = 0; tick < 40 && !byId("b-step").disabled; tick++) byId("b-step").click();
    expect(byId("b-result").rows[1], "CANCELLED_BY_CALLER");
    for (const chip of byId("b-lane").children) expect(chip, parent);
    expect(byId("b-lane").lastElementChild, "combine");
  }
  byId("r-pick").value = "caller";
  byId("r-pick").dispatchEvent(new Event("change"));
  expect(byId("r-table"), parent);
  byId("c-reset").click();
  byId("c-signal").click();
  expect(byId("c-state").rows[0], parent);
  return "Request cancellation passed";
})();
