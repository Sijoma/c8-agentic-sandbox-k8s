// Renders an .excalidraw scene to a standalone SVG in Excalidraw's hand-drawn style: roughjs (which Excalidraw draws
// with) for shapes, and the scene's font, subset and embedded, so that the SVG looks the same on GitHub, where an
// image cannot load fonts. Usage: node render.mjs SCENE FONT_WOFF2 OUT_SVG
import rough from 'roughjs/bundled/rough.cjs.js';
import { readFileSync, writeFileSync } from 'node:fs';

const [sceneFile, fontFile, outFile] = process.argv.slice(2);
const scene = JSON.parse(readFileSync(sceneFile, 'utf8'));
const els = scene.elements.filter((e) => !e.isDeleted);
const gen = rough.generator();
// Excalidraw's font families; the scene uses one, embedded from FONT_WOFF2.
const FAMILIES = { 1: 'Virgil', 2: 'Helvetica', 3: 'Cascadia', 5: 'Excalifont', 6: 'Nunito', 8: 'Comic Shanns' };
const family = FAMILIES[els.find((e) => e.type === 'text')?.fontFamily] || 'Nunito';
const esc = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
for (const e of els) {
  const pts = e.type === 'arrow' ? e.points.map(([px, py]) => [e.x + px, e.y + py]) : [[e.x, e.y], [e.x + e.width, e.y + e.height]];
  for (const [x, y] of pts) { minX = Math.min(minX, x); minY = Math.min(minY, y); maxX = Math.max(maxX, x); maxY = Math.max(maxY, y); }
}
const pad = 24, W = Math.ceil(maxX - minX + 2 * pad), H = Math.ceil(maxY - minY + 2 * pad);
const ox = pad - minX, oy = pad - minY;
const out = [];

const opts = (e) => ({ seed: e.seed, roughness: e.roughness ?? 1, stroke: e.strokeColor, strokeWidth: e.strokeWidth,
  fill: e.backgroundColor === 'transparent' ? undefined : e.backgroundColor, fillStyle: e.fillStyle || 'solid', preserveVertices: true });
const draw = (drawable, e) => {
  for (const p of gen.toPaths(drawable)) {
    const dash = e.strokeStyle === 'dashed' && p.fill === 'none' ? ' stroke-dasharray="10 8"' : '';
    out.push(`<path d="${p.d}" stroke="${p.stroke}" stroke-width="${p.strokeWidth}" fill="${p.fill || 'none'}"${dash} stroke-linecap="round"/>`);
  }
};
const roundRect = (x, y, w, h) => {
  const r = Math.min(32, 0.25 * Math.min(w, h));
  return `M ${x + r} ${y} L ${x + w - r} ${y} Q ${x + w} ${y} ${x + w} ${y + r} L ${x + w} ${y + h - r} Q ${x + w} ${y + h} ${x + w - r} ${y + h}` +
    ` L ${x + r} ${y + h} Q ${x} ${y + h} ${x} ${y + h - r} L ${x} ${y + r} Q ${x} ${y} ${x + r} ${y}`;
};
const head = (e, [x1, y1], [x2, y2]) => { // an arrowhead at (x2, y2), pointing away from (x1, y1)
  const a = Math.atan2(y2 - y1, x2 - x1), len = 16, spread = Math.PI / 7;
  for (const s of [-1, 1]) {
    draw(gen.line(x2, y2, x2 - len * Math.cos(a + s * spread), y2 - len * Math.sin(a + s * spread), { ...opts(e), fill: undefined }), e);
  }
};

for (const e of els.filter((x) => x.type === 'rectangle')) {
  draw(gen.path(roundRect(e.x + ox, e.y + oy, e.width, e.height), opts(e)), e);
}
for (const e of els.filter((x) => x.type === 'arrow')) {
  const pts = e.points.map(([px, py]) => [e.x + ox + px, e.y + oy + py]);
  draw(gen.linearPath(pts, { ...opts(e), fill: undefined }), e);
  if (e.endArrowhead) head(e, pts[pts.length - 2], pts[pts.length - 1]);
  if (e.startArrowhead) head(e, pts[1], pts[0]);
}
for (const e of els.filter((x) => x.type === 'text')) {
  const lines = e.text.split('\n'), lh = e.fontSize * 1.25;
  const anchor = e.textAlign === 'center' ? 'middle' : e.textAlign === 'right' ? 'end' : 'start';
  const x = e.x + ox + (anchor === 'middle' ? e.width / 2 : anchor === 'end' ? e.width : 0);
  const y0 = e.y + oy + e.fontSize;
  out.push(`<text font-family="${family}" font-size="${e.fontSize}" fill="${e.strokeColor}" text-anchor="${anchor}">` +
    lines.map((l, i) => `<tspan x="${x}" y="${y0 + i * lh}">${esc(l)}</tspan>`).join('') + '</text>');
}

const font = readFileSync(fontFile).toString('base64');
const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="${W}" height="${H}">
<!-- Generated from the .excalidraw file of the same name (shapes drawn with roughjs, MIT; ${family} font, OFL-1.1, subset). Edit the .excalidraw file. -->
<defs><style>@font-face { font-family: "${family}"; src: url(data:font/woff2;base64,${font}) format("woff2"); }</style></defs>
<rect width="100%" height="100%" fill="${scene.appState?.viewBackgroundColor || '#ffffff'}"/>
${out.join('\n')}
</svg>
`;
writeFileSync(outFile, svg);
console.log(`${outFile}: ${W}x${H}, ${(svg.length / 1024).toFixed(0)} KiB`);
