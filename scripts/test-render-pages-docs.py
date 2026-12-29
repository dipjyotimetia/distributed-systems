#!/usr/bin/env python3
"""Exercise the Markdown library build with a disposable Git repository."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import sys
import unittest

SCRIPTS = Path(__file__).resolve().parent


class RendererTest(unittest.TestCase):
    def test_rendered_inventory_and_routes(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp) / "repo"
            root.mkdir()
            docs = {
                "README.md": """# Banking guide

[relative](docs/Getting%20Started.md#repeat-1)
[project URL](https://github.com/dipjyotimetia/distributed-systems/blob/main/docs/Getting%20Started.md#repeat)
[source fragment](docs/Getting%20Started.md#L2)
[directory](/docs/)
[script](demo.sh)
![topology](figures/picture.png)
[heading](#banking-guide)
[ignore filesystem-only items](untracked.md)

| A | B |
| - | - |
| one | two |

<section id="raw-section">Shown as text</section>

```mermaid
flowchart LR
  A --> B
```
""",
                "docs/Getting Started.md": "# Getting started\n\n## Repeat\n\n## Repeat\n\n[back](../README.md)\n",
                "docs/README.md": "# Design notes\n",
                ".claude/CLAUDE.md": "# Agent notes\n",
                "figures/picture.png": "fixture only",
                "demo.sh": "#!/bin/sh\n",
            }
            for name, body in docs.items():
                p = root / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(body, encoding="utf-8")
            self.git(root, "init", "-q")
            self.git(root, "add", ".")
            self.git(root, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "fixture")
            (root / "untracked.md").write_text("# Do not publish", encoding="utf-8")
            output = Path(tmp) / "_site"
            (output / "assets").mkdir(parents=True)
            for name in ("reference.css", "library.js", "site.js"):
                (output / "assets" / name).touch()
            (output / "index.html").write_text('<a href="reference/index.html">Docs</a>', encoding="utf-8")
            (output / "start-here.html").touch()
            (output / "tour.html").touch()
            run([sys.executable, str(SCRIPTS / "render-pages-docs.py"), str(output), "--repo-root", str(root)],
                check=True, capture_output=True, text=True)
            run([sys.executable, str(SCRIPTS / "check-pages.py"), str(output)], check=True, capture_output=True, text=True)

            ref = output / "reference"
            self.assertEqual(len(list(ref.rglob("*.html"))), 5)  # four docs, one index
            self.assertTrue((ref / "dot-claude" / "CLAUDE.html").is_file())
            self.assertFalse((ref / "untracked.html").exists())
            self.assertTrue(all(not part.startswith(".") for file in ref.rglob("*.html") for part in file.relative_to(ref).parts))
            main = (ref / "README.html").read_text()
            self.assertIn('href="docs/Getting%20Started.html#repeat-1"', main)
            self.assertIn('href="docs/Getting%20Started.html#repeat"', main)
            self.assertIn('Getting%20Started.md#L2"', main)
            self.assertIn('href="docs/README.html"', main)
            self.assertIn('/demo.sh"', main)
            self.assertIn('raw.githubusercontent.com/dipjyotimetia/distributed-systems/', main)
            self.assertIn('href="#banking-guide"', main)
            self.assertIn('<table>', main)
            self.assertIn('&lt;section', main)
            self.assertNotIn('<section id="raw-section">', main)
            self.assertIn('class="mermaid"', main)
            self.assertIn('href="../README.html"', (ref / "docs/Getting Started.html").read_text())
            self.assertEqual((ref / "index.html").read_text().count("data-doc-search="), 4)

    @staticmethod
    def git(root, *args):
        return run(["git", "-C", str(root), *args], check=True, capture_output=True, text=True)


if __name__ == "__main__":
    unittest.main()
