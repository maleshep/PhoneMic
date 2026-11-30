// Draws the "Phone meter" icon into icons/icon.ico (run: node make-icon.js).
// Every size is drawn from the shapes with anti-aliasing, not shrunk from one big image,
// so small sizes stay crisp. No packages needed.
const fs = require("fs");
const path = require("path");
const zlib = require("zlib");

const SIZES = [16, 20, 24, 28, 32, 40, 48, 56, 64, 72, 84, 96, 112, 128, 192, 256];
const LIME = [198, 255, 61];
const INK = [14, 14, 18];
const BARS = [[28, 34, 42], [35, 27, 49], [42, 31, 45], [49, 35, 41]]; // x, top, bottom
const SMALL_BARS = [[29, 32, 44], [38, 24, 52], [47, 29, 47]]; // three thicker bars below 28 px
const SAMPLES = 8;

// Rounded rectangle on the 76-unit design grid.
const rounded = (x1, y1, x2, y2, r) => (x, y) => {
  if (x < x1 || x > x2 || y < y1 || y > y2) return false;
  const dx = Math.max(x1 + r - x, 0, x - (x2 - r));
  const dy = Math.max(y1 + r - y, 0, y - (y2 - r));
  return dx * dx + dy * dy <= r * r;
};

function render(size) {
  const [bars, width] = size < 28 ? [SMALL_BARS, 5.8] : [BARS, 4.4];
  const layers = [
    [rounded(0, 0, 76, 76, 18), LIME],
    [rounded(20, 9, 56, 67, 10), INK],
    ...bars.map(([x, top, bottom]) => [rounded(x - width / 2, top - width / 2, x + width / 2, bottom + width / 2, width / 2), LIME]),
  ];
  const pixels = Buffer.alloc(size * size * 4);
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      const sum = [0, 0, 0];
      let covered = 0;
      for (let sy = 0; sy < SAMPLES; sy++) {
        for (let sx = 0; sx < SAMPLES; sx++) {
          const x = ((px + (sx + 0.5) / SAMPLES) * 76) / size;
          const y = ((py + (sy + 0.5) / SAMPLES) * 76) / size;
          let colour = null;
          for (const [inside, c] of layers) if (inside(x, y)) colour = c;
          if (colour) {
            covered++;
            colour.forEach((v, i) => (sum[i] += v));
          }
        }
      }
      const at = (py * size + px) * 4;
      if (covered) sum.forEach((v, i) => (pixels[at + i] = Math.round(v / covered)));
      pixels[at + 3] = Math.round((covered / SAMPLES ** 2) * 255);
    }
  }
  return pixels;
}

// Classic bitmap frames for small sizes (every part of Windows reads them); PNG for 256.
function bitmap(size, rgba) {
  const header = Buffer.alloc(40);
  header.writeUInt32LE(40, 0);
  header.writeInt32LE(size, 4);
  header.writeInt32LE(size * 2, 8);
  header.writeUInt16LE(1, 12);
  header.writeUInt16LE(32, 14);
  const body = Buffer.alloc(size * size * 4);
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const from = ((size - 1 - y) * size + x) * 4;
      const to = (y * size + x) * 4;
      body.set([rgba[from + 2], rgba[from + 1], rgba[from], rgba[from + 3]], to);
    }
  }
  return Buffer.concat([header, body, Buffer.alloc(Math.ceil(size / 32) * 4 * size)]);
}

function png(size, rgba) {
  const chunk = (type, data) => {
    const body = Buffer.concat([Buffer.from(type), data]);
    const out = Buffer.alloc(body.length + 8);
    out.writeUInt32BE(data.length, 0);
    body.copy(out, 4);
    out.writeUInt32BE(zlib.crc32(body), body.length + 4);
    return out;
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(size, 0);
  head.writeUInt32BE(size, 4);
  head.set([8, 6, 0, 0, 0], 8);
  const rows = [];
  for (let y = 0; y < size; y++) rows.push(Buffer.from([0]), rgba.subarray(y * size * 4, (y + 1) * size * 4));
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk("IHDR", head),
    chunk("IDAT", zlib.deflateSync(Buffer.concat(rows))),
    chunk("IEND", Buffer.alloc(0)),
  ]);
}

const frames = SIZES.map((size) => ({ size, data: size === 256 ? png(size, render(size)) : bitmap(size, render(size)) }));
const header = Buffer.alloc(6 + frames.length * 16);
header.writeUInt16LE(1, 2);
header.writeUInt16LE(frames.length, 4);
let offset = header.length;
frames.forEach(({ size, data }, i) => {
  const at = 6 + i * 16;
  header.set([size % 256, size % 256, 0, 0], at);
  header.writeUInt16LE(1, at + 4);
  header.writeUInt16LE(32, at + 6);
  header.writeUInt32LE(data.length, at + 8);
  header.writeUInt32LE(offset, at + 12);
  offset += data.length;
});

const folder = path.join(__dirname, "icons");
fs.mkdirSync(folder, { recursive: true });
fs.writeFileSync(path.join(folder, "icon.ico"), Buffer.concat([header, ...frames.map((f) => f.data)]));
fs.writeFileSync(path.join(folder, "icon.png"), png(256, render(256)));
console.log("wrote icons/icon.ico and icons/icon.png");
