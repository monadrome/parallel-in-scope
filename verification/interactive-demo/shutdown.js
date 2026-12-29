// Run on interactive-demo.html. Compare the final highlighted code with the pool state.
(() => {
  const control = name => document.getElementById("rt-" + name);
  for (const stuck of [true, false]) {
    control("stuck").checked = stuck;
    control("reset").click();
    for (let step = 0; step < 12 && !control("next").disabled; step++) control("next").click();
    const lines = [...control("code").querySelectorAll(".on")].map(line => line.textContent).join("\n");
    const running = control("exec").textContent.includes("running");
    if (!control("next").disabled || running !== stuck ||
        (stuck ? !lines.includes("LOGGER.warn") || lines.includes(".shutdown") :
          !lines.includes("ioPool.shutdown()") || !lines.includes("cpuPool.shutdown()"))) {
      throw new Error("stuck=" + stuck + " " + control("exec").textContent + "\n" + lines);
    }
  }
  return "Shutdown paths passed";
})();
