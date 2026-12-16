// Subsets the Virgil font (Excalidraw's hand-drawn font, SIL OFL 1.1) to the characters of a scene, as WOFF2.
// Usage: node subset-font.mjs SCENE VIRGIL_TTF OUT_WOFF2
import subsetFont from 'subset-font';
import { readFileSync, writeFileSync } from 'node:fs';
const scene = JSON.parse(readFileSync(process.argv[2], 'utf8'));
const chars = [...new Set(scene.elements.filter(e => e.type === 'text').map(e => e.text).join('') + ' 0123456789')].join('');
const font = readFileSync(process.argv[3]);
const out = await subsetFont(font, chars, { targetFormat: 'woff2' });
writeFileSync(process.argv[4], out);
console.log('chars', chars.length, 'woff2 bytes', out.length);
