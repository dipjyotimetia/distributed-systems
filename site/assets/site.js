// Renders the <pre class="mermaid"> diagrams in the site's editorial palette (light or dark).
// Without JavaScript the diagram source stays readable as text.
import mermaid from "https://cdn.jsdelivr.net/npm/mermaid@11.12.1/dist/mermaid.esm.min.mjs";

// Mermaid's colour maths cannot parse oklch(), so resolve each token to rgb via a canvas.
const ctx = document.createElement("canvas").getContext("2d", { willReadFrequently: true });
const styles = getComputedStyle(document.documentElement);
function token(name) {
  ctx.clearRect(0, 0, 1, 1);
  ctx.fillStyle = styles.getPropertyValue(name).trim();
  ctx.fillRect(0, 0, 1, 1);
  const [r, g, b] = ctx.getImageData(0, 0, 1, 1).data;
  return `#${[r, g, b].map((v) => v.toString(16).padStart(2, "0")).join("")}`;
}

const paper = token("--color-paper");
const paper2 = token("--color-paper-2");
const paper3 = token("--color-paper-3");
const ink = token("--color-ink");
const muted = token("--color-muted");
const accent = token("--color-accent");
const dark = matchMedia("(prefers-color-scheme: dark)").matches;

mermaid.initialize({
  startOnLoad: false,
  securityLevel: "strict",
  theme: "base",
  fontFamily: styles.getPropertyValue("--font-label"),
  themeVariables: {
    darkMode: dark,
    background: paper,
    primaryColor: paper,
    primaryTextColor: ink,
    primaryBorderColor: ink,
    secondaryColor: paper3,
    tertiaryColor: paper3,
    lineColor: muted,
    textColor: ink,
    mainBkg: paper,
    nodeBorder: ink,
    clusterBkg: paper3,
    clusterBorder: muted,
    edgeLabelBackground: paper2,
    actorBkg: paper,
    actorBorder: ink,
    actorTextColor: ink,
    actorLineColor: muted,
    signalColor: ink,
    tertiaryBorderColor: accent,
    signalTextColor: ink,
    noteBkgColor: paper3,
    noteTextColor: ink,
    noteBorderColor: muted,
    labelBoxBkgColor: paper3,
    labelBoxBorderColor: muted,
    labelTextColor: ink,
    loopTextColor: ink,
    activationBkgColor: paper3,
    activationBorderColor: accent,
    fontSize: "15px",
  },
  flowchart: { curve: "basis", htmlLabels: true },
  sequence: { mirrorActors: false },
});

mermaid.run({ querySelector: "pre.mermaid" });
