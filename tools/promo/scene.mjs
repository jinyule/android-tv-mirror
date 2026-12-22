// 画宣传图里那张横版风景（黄昏的湖、山和热气球），输出一个 1920×1080 的 SVG。
// 全是代码画的，随机数种子固定，每次画出来一样。用法：node scene.mjs > scene.svg
const W = 1920, H = 1080, HORIZON = 690;

let seed = 20261222;
const rnd = () => { // mulberry32
  seed = (seed + 0x6D2B79F5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};
const between = (a, b) => a + (b - a) * rnd();
const n = v => +v.toFixed(1);
const out = [];
const add = s => out.push(s);

/** 折线山脊：给几个控制点，中间按中点位移加起伏。 */
function ridge(points, rough, depth) {
  let p = points.map(q => [...q]);
  for (let d = 0; d < depth; d++) {
    const next = [p[0]];
    for (let i = 1; i < p.length; i++) {
      const [x0, y0] = p[i - 1], [x1, y1] = p[i];
      next.push([(x0 + x1) / 2, (y0 + y1) / 2 + between(-1, 1) * rough * Math.hypot(x1 - x0, y1 - y0)], p[i]);
    }
    p = next;
  }
  return p;
}
const line = p => p.map(([x, y], i) => `${i ? 'L' : 'M'}${n(x)},${n(y)}`).join('');
const fillDown = (p, bottom) => `${line(p)}L${n(p[p.length - 1][0])},${bottom}L${n(p[0][0])},${bottom}Z`;

/** 一棵松树：几层锯齿，左右略不对称。 */
function pine(x, base, h) {
  const layers = 6, w = h * 0.34;
  let left = '', right = [];
  for (let i = 0; i < layers; i++) {
    const t = (i + 1) / layers;
    const y = base - h + h * 0.94 * t;
    const half = w * 0.5 * Math.pow(t, 0.85);
    const l = half * between(0.88, 1.1), r = half * between(0.88, 1.1);
    left += `L${n(x - l)},${n(y)}L${n(x - l * 0.52)},${n(y - h * 0.02)}`;
    right.unshift(`L${n(x + r * 0.52)},${n(y - h * 0.02)}L${n(x + r)},${n(y)}`);
  }
  // 右边从下往上走（unshift 已经把层倒过来了）
  return `M${n(x)},${n(base - h)}${left}L${n(x - h * 0.02)},${n(base)}L${n(x + h * 0.02)},${n(base)}${right.join('')}Z`;
}

/** 热气球：条纹用不同宽度的椭圆弧拼出来，看着是鼓的。 */
function balloon(x, y, r, colors, id) {
  const neck = r * 1.32, k = r * 0.2;
  const edge = f => `C${n(f * r * 1.32)},${n(-r * 0.98)} ${n(f * r * 1.22)},${n(r * 0.42)} ${n(f * k)},${n(neck)}`;
  const env = `M0,${n(-r)}${edge(1)}L${n(-k)},${n(neck)}C${n(-r * 1.22)},${n(r * 0.42)} ${n(-r * 1.32)},${n(-r * 0.98)} 0,${n(-r)}Z`;
  const cuts = [-1, -0.8, -0.48, -0.16, 0.16, 0.48, 0.8, 1];
  let s = `<g transform="translate(${x},${y})">`;
  s += `<clipPath id="${id}c"><path d="${env}"/></clipPath><g clip-path="url(#${id}c)">`;
  for (let i = 0; i + 1 < cuts.length; i++) {
    const a = cuts[i], b = cuts[i + 1];
    s += `<path fill="${colors[i % colors.length]}" d="M0,${n(-r)}${edge(b)}L${n(a * k)},${n(neck)}`
      + `C${n(a * r * 1.22)},${n(r * 0.42)} ${n(a * r * 1.32)},${n(-r * 0.98)} 0,${n(-r)}Z"/>`;
  }
  s += `<rect x="${n(-r * 1.3)}" y="${n(-r)}" width="${n(r * 2.6)}" height="${n(r * 2.4)}" fill="url(#ballShade)"/>`;
  s += `<rect x="${n(-r * 1.3)}" y="${n(-r)}" width="${n(r * 2.6)}" height="${n(r * 2.4)}" fill="url(#ballGlow)"/></g>`;
  const by = neck + r * 0.36, bw = r * 0.17;
  s += `<path d="M${n(-k)},${n(neck)}L${n(-bw)},${n(by)}M${n(k)},${n(neck)}L${n(bw)},${n(by)}M0,${n(neck)}V${n(by)}" stroke="#3a2233" stroke-width="${n(Math.max(1, r * 0.018))}" fill="none"/>`;
  s += `<path d="M${n(-bw * 1.1)},${n(by)}H${n(bw * 1.1)}L${n(bw * 0.9)},${n(by + r * 0.24)}Q0,${n(by + r * 0.29)} ${n(-bw * 0.9)},${n(by + r * 0.24)}Z" fill="#4a2a2c"/>`;
  s += `<rect x="${n(-bw * 1.18)}" y="${n(by - r * 0.02)}" width="${n(bw * 2.36)}" height="${n(r * 0.055)}" rx="${n(r * 0.02)}" fill="#f0b25a"/></g>`;
  return s;
}

/** 一条被夕阳照亮的云：几个扁椭圆叠在一起。 */
function cloud(x, y, w, h, fill, op) {
  let s = `<g fill="${fill}" opacity="${op}">`;
  s += `<ellipse cx="${x}" cy="${y}" rx="${w / 2}" ry="${n(h * 0.28)}"/>`;
  const c = Math.max(4, Math.round(w / 70));
  for (let i = 0; i < c; i++) {
    const t = (i + 0.5) / c, bump = Math.sin(Math.PI * t);
    s += `<ellipse cx="${n(x - w * 0.4 + w * 0.8 * t)}" cy="${n(y - h * 0.18 * bump - between(0, h * 0.12))}" rx="${n(w * between(0.09, 0.15))}" ry="${n(h * (0.18 + 0.34 * bump * between(0.6, 1)))}"/>`;
  }
  return s + '</g>';
}

add(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="${W}" height="${H}">`);
add(`<defs>
<linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">
<stop offset="0" stop-color="#1b2350"/><stop offset=".26" stop-color="#453a78"/><stop offset=".5" stop-color="#a4557f"/>
<stop offset=".7" stop-color="#ec7f5c"/><stop offset=".87" stop-color="#fdb35f"/><stop offset="1" stop-color="#ffdf9c"/></linearGradient>
<radialGradient id="glow"><stop offset="0" stop-color="#fff0c0" stop-opacity=".95"/><stop offset=".22" stop-color="#ffd27c" stop-opacity=".6"/>
<stop offset=".6" stop-color="#ffab5e" stop-opacity=".2"/><stop offset="1" stop-color="#ff9a5a" stop-opacity="0"/></radialGradient>
<linearGradient id="lake" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#ffc67a"/><stop offset=".2" stop-color="#e88862"/>
<stop offset=".55" stop-color="#8a4c78"/><stop offset="1" stop-color="#2c2a5c"/></linearGradient>
<linearGradient id="m1" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#b5688a"/><stop offset="1" stop-color="#f2a077"/></linearGradient>
<linearGradient id="m2" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#7d4a80"/><stop offset="1" stop-color="#cf7a78"/></linearGradient>
<linearGradient id="m3" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#4d3a72"/><stop offset="1" stop-color="#8f5278"/></linearGradient>
<linearGradient id="m4" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#2c2957"/><stop offset="1" stop-color="#4a356a"/></linearGradient>
<linearGradient id="fg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#1b1d42"/><stop offset="1" stop-color="#0c0e24"/></linearGradient>
<linearGradient id="ballShade" x1="0" y1="0" x2="1" y2="0"><stop offset="0" stop-color="#2a1440" stop-opacity=".62"/><stop offset=".42" stop-color="#2a1440" stop-opacity=".1"/>
<stop offset=".72" stop-color="#fff" stop-opacity=".1"/><stop offset="1" stop-color="#ffe3a8" stop-opacity=".32"/></linearGradient>
<linearGradient id="ballGlow" x1="0" y1="0" x2="0" y2="1"><stop offset=".5" stop-color="#ffcf70" stop-opacity="0"/><stop offset="1" stop-color="#ffcf70" stop-opacity=".55"/></linearGradient>
<linearGradient id="fade" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".62"/><stop offset="1" stop-color="#fff" stop-opacity="0"/></linearGradient>
<mask id="refl"><rect x="0" y="${HORIZON}" width="${W}" height="260" fill="url(#fade)"/></mask>
<filter id="soft" x="-5%" y="-5%" width="110%" height="110%"><feGaussianBlur stdDeviation="3 1.2"/></filter>
<filter id="haze" x="-10%" y="-60%" width="120%" height="220%"><feGaussianBlur stdDeviation="40 14"/></filter>
<filter id="cloudBlur" x="-10%" y="-40%" width="120%" height="180%"><feGaussianBlur stdDeviation="5 2.4"/></filter>
<radialGradient id="lamp"><stop offset="0" stop-color="#ffcf70" stop-opacity=".75"/><stop offset="1" stop-color="#ffb14d" stop-opacity="0"/></radialGradient>
</defs>`);

// 天空、星星、太阳
const SUN = [1215, 560];
add(`<rect width="${W}" height="${HORIZON + 4}" fill="url(#sky)"/>`);
for (let i = 0; i < 90; i++) {
  const y = between(8, 260);
  add(`<circle cx="${n(between(0, W))}" cy="${n(y)}" r="${n(between(0.7, 1.9))}" fill="#fff" opacity="${n((1 - y / 300) * between(0.3, 0.9))}"/>`);
}
add(`<circle cx="${SUN[0]}" cy="${SUN[1]}" r="620" fill="url(#glow)"/>`);
add(`<circle cx="${SUN[0]}" cy="${SUN[1]}" r="84" fill="#fff3cf"/>`);
add('<g filter="url(#cloudBlur)">');
add(cloud(1540, 252, 560, 74, '#d9708a', 0.62));
add(cloud(1690, 236, 330, 48, '#ffb184', 0.6));
add(cloud(880, 196, 420, 50, '#a45a8c', 0.6));
add(cloud(170, 330, 520, 66, '#c9688a', 0.55));
add(cloud(1090, 420, 620, 42, '#ffb878', 0.6));
add(cloud(1700, 440, 460, 44, '#ffc489', 0.6));
add(cloud(330, 486, 520, 38, '#ffb37e', 0.55));
add('</g>');

// 远近四层山；主峰有受光面
const far = ridge([[-20, 560], [180, 478], [420, 556], [640, 470], [860, 566], [1080, 520], [1330, 570], [1560, 474], [1760, 540], [1940, 490]], 0.13, 5);
const mid = ridge([[-20, 610], [150, 560], [330, 436], [470, 520], [640, 588], [900, 640], [1200, 662], [1420, 600], [1600, 500], [1730, 408], [1850, 500], [1940, 540]], 0.11, 5);
const near = ridge([[-20, 566], [110, 598], [300, 640], [560, 672], [900, 690], [1240, 690], [1480, 668], [1700, 618], [1940, 572]], 0.07, 5);
const lit = (from, to, back) => {
  const edge = mid.filter(q => q[0] >= Math.min(from, to) && q[0] <= Math.max(from, to));
  if (to < from) edge.reverse();
  return `<path d="${line(edge)}L${back.map(q => q.map(n).join(',')).join('L')}Z" fill="#ffb68a" opacity=".38"/>`;
};
const mountains = `<path d="${fillDown(far, HORIZON + 2)}" fill="url(#m1)"/><path d="${fillDown(mid, HORIZON + 2)}" fill="url(#m2)"/>`
  // 两座主峰朝太阳那一面亮一些：左峰的右坡、右峰的左坡，外沿贴着山脊走
  + lit(330, 800, [[640, 700], [470, 690], [420, 640], [436, 590], [366, 548], [384, 500], [344, 470]])
  + lit(1730, 1330, [[1450, 700], [1600, 690], [1650, 630], [1636, 580], [1702, 528], [1684, 480], [1718, 446]])
  + `<path d="${fillDown(near, HORIZON + 2)}" fill="url(#m3)"/>`;
add(`<g id="mtn">${mountains}</g>`);
add(`<ellipse cx="960" cy="${HORIZON - 6}" rx="1100" ry="26" fill="#ffd9a0" opacity=".5" filter="url(#haze)"/>`);

// 湖：倒影 + 夕阳的碎光
add(`<rect y="${HORIZON}" width="${W}" height="${H - HORIZON}" fill="url(#lake)"/>`);
add(`<g mask="url(#refl)"><use href="#mtn" transform="translate(0,${2 * HORIZON}) scale(1,-1)" filter="url(#soft)" opacity=".8"/></g>`);
for (let i = 0; i < 150; i++) {
  const t = Math.pow(rnd(), 1.25), y = HORIZON + 5 + t * 300, spread = 46 + t * 190;
  const x = SUN[0] + (rnd() + rnd() - 1) * spread, w = between(16, 70) * (0.6 + t);
  add(`<rect x="${n(x - w / 2)}" y="${n(y)}" width="${n(w)}" height="${n(1.6 + t * 3.6)}" rx="2" fill="#fff0c4" opacity="${n(between(0.35, 0.85) * (1 - t * 0.55))}"/>`);
}
for (let i = 0; i < 80; i++) {
  const t = rnd(), y = HORIZON + 14 + t * 280, w = between(40, 190) * (0.5 + t);
  add(`<rect x="${n(between(-40, W))}" y="${n(y)}" width="${n(w)}" height="${n(1.2 + t * 1.8)}" rx="1" fill="${rnd() < 0.5 ? '#ffc793' : '#4b2f66'}" opacity="${n(between(0.14, 0.34))}"/>`);
}

// 湖上一只小帆船
add(`<g transform="translate(905,742)"><path d="M-46,0H50Q38,20 22,20H-24Q-40,16 -46,0Z" fill="#2a2048"/><path d="M2,-6V-96L48,-10Z" fill="#fff1d2"/><path d="M-4,-6V-84L-38,-10Z" fill="#f3b54a"/>
<path d="M0,2V-100" stroke="#2a2048" stroke-width="3"/><path d="M-40,26H44M-24,34H30M-14,42H16" stroke="#2a2048" stroke-width="3" opacity=".45" stroke-linecap="round"/></g>`);

// 气球：一大两小
add(balloon(560, 262, 128, ['#d9503f', '#f3b54a', '#fff0d6', '#e0693f', '#fff0d6', '#f3b54a', '#d9503f'], 'a'));
add(balloon(1448, 196, 60, ['#2f7f8c', '#fff0d6', '#3fa3a0', '#f3b54a', '#3fa3a0', '#fff0d6', '#2f7f8c'], 'b'));
add(balloon(958, 388, 34, ['#8a3f7c', '#f3b54a', '#c65b86', '#fff0d6', '#c65b86', '#f3b54a', '#8a3f7c'], 'd'));
// 鸟
for (const [x, y, s] of [[1010, 250, 15], [1052, 232, 12], [1086, 262, 11], [1120, 240, 9], [1034, 286, 9]]) {
  add(`<path d="M${x - s},${y - s * 0.45}Q${x - s * 0.4},${y - s * 0.75} ${x},${y}Q${x + s * 0.4},${y - s * 0.75} ${x + s},${y - s * 0.45}" stroke="#2c2048" stroke-width="${n(s * 0.2)}" fill="none" stroke-linecap="round"/>`);
}

// 近岸：左右两片坡和松林
const leftShore = ridge([[-20, 800], [160, 822], [330, 868], [520, 918], [760, 964], [1100, 1030]], 0.035, 5);
const rightShore = ridge([[900, 1030], [1240, 958], [1440, 896], [1620, 838], [1780, 806], [1940, 786]], 0.035, 5);
const yAt = (p, x) => { for (let i = 1; i < p.length; i++) if (p[i][0] >= x) return p[i][1]; return p[p.length - 1][1]; };
const forest = (shore, x0, x1, count, hMin, hMax, fill, dy) => {
  let d = '';
  const xs = Array.from({ length: count }, (_, i) => x0 + (x1 - x0) * (i + between(0.1, 0.9)) / count);
  for (const x of xs) d += pine(x, yAt(shore, x) + dy, between(hMin, hMax));
  add(`<path d="${d}" fill="${fill}"/>`);
};
forest(leftShore, -10, 330, 17, 96, 176, 'url(#m4)', 14);
forest(rightShore, 1610, 1930, 15, 96, 178, 'url(#m4)', 14);
// 右岸的小木屋，窗里亮着灯，湖面上有一点灯光
add(`<g transform="translate(1500,846)"><circle cx="20" cy="-34" r="150" fill="url(#lamp)" opacity=".55"/>
<path d="M-62,60V-46H102V60Z" fill="#33244a"/><path d="M-84,-42L-22,-104H72L124,-42Z" fill="#1a1838"/><rect x="60" y="-122" width="18" height="40" fill="#1a1838"/>
<rect x="-38" y="-30" width="34" height="30" rx="2" fill="#ffd27a"/><path d="M-21,-30v30M-38,-15h34" stroke="#33244a" stroke-width="3"/>
<rect x="50" y="-30" width="34" height="30" rx="2" fill="#ffd27a"/><path d="M67,-30v30M50,-15h34" stroke="#33244a" stroke-width="3"/>
<path d="M12,40V-28H36V40Z" fill="#6d3d2e"/></g>`);
add(`<path d="M1570,716c14,-16 -10,-26 6,-44c14,-16 -4,-26 10,-42" stroke="#e9b9b0" stroke-width="9" fill="none" opacity=".32" stroke-linecap="round" filter="url(#cloudBlur)"/>`);
add(`<path d="${fillDown(leftShore, H)}" fill="url(#fg)"/><path d="${fillDown(rightShore, H)}" fill="url(#fg)"/>`);

const bottom = ridge([[-20, 930], [220, 962], [520, 1012], [960, 1040], [1380, 1008], [1700, 954], [1940, 916]], 0.03, 5);
forest(bottom, -20, 260, 8, 170, 290, '#12132e', 20);
forest(bottom, 1690, 1950, 8, 170, 290, '#12132e', 20);
add(`<path d="${fillDown(bottom, H)}" fill="#0f1028"/>`);
add('</svg>');
console.log(out.join('\n'));
