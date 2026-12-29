# Check the published documentation locally

## Rendered navigation and search <a id="rendered-site"></a>

[Build the site](../contributing/documentation.md#verify-docs) and run this from the repository root.
Check generated heading IDs and explicit bookmarks together. An ID can occur on different pages,
but two elements on one page can send a reader to the wrong section.

```sh
python3 - <<'CHECK_IDS'
from html.parser import HTMLParser
from pathlib import Path

class Page(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.path = path
        self.ids = set()

    def handle_starttag(self, tag, attrs):
        anchor = dict(attrs).get("id")
        if anchor is None:
            return
        if anchor in self.ids:
            raise SystemExit(f"{self.path} has duplicate id {anchor!r}")
        self.ids.add(anchor)

pages = sorted(Path("mkdocs/site").rglob("*.html"))
if not pages:
    raise SystemExit("Build the site first")
for path in pages:
    parser = Page(path)
    parser.feed(path.read_text(encoding="utf-8"))
    parser.close()
print(f"Checked {len(pages)} pages")
CHECK_IDS
```

When moving a section, open its previous URL with the fragment in both languages.
Check the text under the heading. For example, serve the build with
`python3 -m http.server 8000 --bind 127.0.0.1 --directory mkdocs/site`.
Search for `GroupStart` at `http://127.0.0.1:8000/` and in the Chinese edition.
The current guides should lead to group settings before the first member.
Older migration instructions remain available by version.

## Interactive scenarios <a id="simulators"></a>

Open [the demo](../docs/en/interactive-demo.html) in a browser. Reload before each check and
run the linked JavaScript as a DevTools snippet. Repeat the rejection check on the
[failure simulator](../docs/en/failure-simulator.html). A mismatch throws an error.
Compare the same ordering of events with the Java tests before changing expectations.

| Snippet | Expected observation | Java coverage |
|---|---|---|
| [Batch rejection](interactive-demo/batch-rejection.js) | Reject the second handoff for six inputs. Positions two through six fail with `SUBMISSION_REJECTED`. The first succeeds under `AWAIT_ALL` or with a window of one. With a window of three, `FAIL_FAST` cancels the still-pending first task. | `SlidingWindowSubmitterTest` covers rejection of the suffix. |
| [Group cancellation](interactive-demo/group-cancellation.js) | Cancelling the adopted source directly gives the member `CANCELLED_BY_CALLER` and the group `CANCELLED_BY_MEMBER`. Under `FAIL_FAST`, unfinished siblings report `CANCELLED_BY_PARENT_SCOPE`. A failure instead stops them with `ABORTED_BY_FAIL_FAST`. | `TaskGroupAdoptedFutureTest` covers direct member cancellation. |
| [Request cancellation](interactive-demo/request-cancellation.js) | A winning request signal gives the scope `CANCELLED_BY_CALLER` and its cancelled tasks `CANCELLED_BY_PARENT_SCOPE`. | `RequestCancellationTest` covers signals before and during execution. |
| [Shutdown](interactive-demo/shutdown.js) | A failed quiescence wait leaves the pools running in the example. A successful wait reaches both shutdown calls. | `ParRuntimeQuiescenceTest` covers waiting for outstanding executions. |
