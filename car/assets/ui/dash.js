'use strict';
/*
 * 声浪的仪表。底板、表盘、指针是画好的图片（ui/dash/，画法在 tools/dash），刻度、数字、灯和路在这里画。
 * 不用 canvas：有的安卓 WebView 里画了也显示不出来。
 * 画面高 1000，正中间是 x=0，两边最宽到 ±1400，露出多少看屏幕。±750 以内一定看得见，要紧的都放在里面。
 * 每套主题一个文件 dash/<编号>.js，用到了才读：
 *   LOOK.编号 = {pics: [用到的图], fonts: [用到的字体], tone: 底色, make: function (D) { 摆好东西; return function (v) { 每一帧怎么动 }; }}
 */
var LOOKS = [
  ['yellow', '黄盘跑车'], ['track', '赛道'], ['retro', '八零'], ['grid', '工业'], ['pixel', '像素'],
  ['unicorn', '白翼高达'], ['visor', '机甲少女'], ['bull', '烈焰超跑'],
  ['tourbillon', '机械超跑'], ['f1wheel', '方程式'], ['initial', '秋名车神'],
  ['manga', '热血漫画'], ['warp', '星舰跃迁']
];
var LOOK = {};
var D_NS = 'http://www.w3.org/2000/svg', D_IMG = {}, D_HI = (window.devicePixelRatio || 1) > 1.5;

/* ---- 算位置：角度从正上方起，顺时针 ---- */

function dAt(x, y, r, a) { a = (a - 90) * Math.PI / 180; return [x + r * Math.cos(a), y + r * Math.sin(a)]; }
function dNum(n) { return Math.round(n * 10) / 10; }
function dPt(p) { return dNum(p[0]) + ' ' + dNum(p[1]); }
/** 一段弧线 */
function dArc(x, y, r, a, b) { return 'M' + dPt(dAt(x, y, r, a)) + 'A' + r + ' ' + r + ' 0 ' + (Math.abs(b - a) > 180 ? 1 : 0) + ' ' + (b > a ? 1 : 0) + ' ' + dPt(dAt(x, y, r, b)); }
/** 一块环：r 到 R，a 到 b */
function dRing(x, y, r, R, a, b) {
  var big = Math.abs(b - a) > 180 ? 1 : 0, way = b > a ? 1 : 0;
  return 'M' + dPt(dAt(x, y, R, a)) + 'A' + R + ' ' + R + ' 0 ' + big + ' ' + way + ' ' + dPt(dAt(x, y, R, b)) + 'L' + dPt(dAt(x, y, r, b)) + 'A' + r + ' ' + r + ' 0 ' + big + ' ' + (1 - way) + ' ' + dPt(dAt(x, y, r, a)) + 'z';
}
/** 刻度：a 到 b 分 n 格，每 skip 格空出来（那里画长的） */
function dTicks(x, y, r, R, a, b, n, skip) {
  var d = '';
  for (var i = 0; i <= n; i++) if (!skip || i % skip) d += 'M' + dPt(dAt(x, y, r, a + (b - a) * i / n)) + 'L' + dPt(dAt(x, y, R, a + (b - a) * i / n));
  return d;
}
function dRun(n, f) { var s = ''; for (var i = 0; i < n; i++) s += f(i); return s; }
function dLim(v, a, b) { return v < a ? a : v > b ? b : v; }
function dMix(a, b, t) { return a + (b - a) * t; }

/** 转速表怎么分格：most 满刻度，n 几大格，each 每大格多少转，by 除以多少写数字，red 红线 */
function dRev(E) {
  var each = E.cut > 12000 ? 2000 : E.cut > 3200 ? 1000 : 500, n = Math.ceil(E.cut * 1.04 / each);
  var by = each === 500 ? 100 : 1000;
  return {most: n * each, n: n, each: each, by: by, unit: '×' + by, red: E.red, say: function (i) { return String(i * each / by); }};
}
/** 车速表：满刻度、几大格 */
function dKmh(E) {
  var most = [120, 160, 200, 240, 280, 320, 360, 400].filter(function (x) { return x >= E.fast * 1.02; })[0] || 440, each = most > 240 ? 40 : 20;
  return {most: most, each: each, n: most / each, say: function (i) { return String(i * each); }};
}
/** 几挡。挡杆在哪从车上读得到时，P、R、N 照实写 */
function dGear(v) { return ['', 'P', 'R', 'N'][v.lever || 0] || (v.gear > 0 ? String(v.gear) : 'N'); }
function dClock() { var d = new Date(); return ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2); }

/* ---- 路：假想的一条弯路，跟着 v.way 往前走。每套主题看到的是同一条 ---- */

/** 走到第几米时，路往右弯多少（1/米） */
function dBend(s) { return 0.0042 * Math.sin(s / 83) * Math.sin(s / 47 + 1) + 0.0022 * Math.sin(s / 29 + 2) * Math.sin(s / 131); }
/** 下一个像样的弯：{far 还有几米, right 往右, tight 1（急）~6（缓）} */
function dNext(dist) {
  for (var z = 10, best = 0, at = 0; z < 420; z += 5) {
    var k = dBend(dist + z);
    if (Math.abs(k) > Math.abs(best)) { best = k; at = z; } else if (Math.abs(best) > 0.0021 && Math.abs(k) < Math.abs(best) * 0.7) break;
  }
  return {far: at, right: best > 0, tight: dLim(Math.round(7.2 - Math.abs(best) * 1250), 1, 6)};
}
/**
 * 透视的路。o = {x 正中在哪, y 地平线, f 多宽的视角, eye 眼睛离地几米, half 半边路几米, near far 从几米看到几米}
 * 返回 {at(偏右几米, 几米远) → 屏幕上哪一点, edge(偏右几米) 一条边线, face(左, 右) 一整块路面, dash(偏右几米, 线宽, 一段几米, 隔几米) 虚线}
 */
function dRoad(o, v) {
  var n = 22, Z = [], X = [], x = 0, h = 0, was = 0, near = o.near || 4, far = o.far || 220;
  for (var i = 0; i <= n; i++) { var z = near * Math.pow(far / near, i / n), dz = z - was; h += dBend(v.way + (z + was) / 2) * dz; x += h * dz; was = z; Z.push(z); X.push(x); }
  function mid(z) { var i = dLim(Math.log(z / near) / Math.log(far / near) * n, 0, n), j = Math.min(n - 1, Math.floor(i)); return X[j] + (X[j + 1] - X[j]) * (i - j); }
  function at(off, z) { var k = o.f / z; return [o.x + (mid(z) + off) * k, o.y + o.eye * k]; }
  function side(off, back) { var d = ''; for (var i = 0; i <= n; i++) d += (i ? 'L' : '') + dPt(at(off, Z[back ? n - i : i])); return d; }
  return {
    at: at,
    edge: function (off) { return 'M' + side(off); },
    face: function (l, r) { return 'M' + side(l) + 'L' + side(r, true) + 'z'; },
    dash: function (off, w, len, gap) {
      var d = '';
      for (var s = Math.floor((v.way + near) / gap) * gap; s < v.way + far * 0.7; s += gap) {
        var a = Math.max(near, s - v.way), b = s + len - v.way;
        if (b > near) d += 'M' + dPt(at(off - w / 2, a)) + 'L' + dPt(at(off - w / 2, b)) + 'L' + dPt(at(off + w / 2, b)) + 'L' + dPt(at(off + w / 2, a)) + 'z';
      }
      return d;
    }
  };
}
/** 往左滚的曲线：push 一个 0~1 的数，path 画在哪一块里 */
function dTrace(n) {
  var a = [];
  return {
    push: function (y) { a.push(dLim(y, 0, 1)); if (a.length > n) a.shift(); },
    path: function (x, y, w, h) { return a.length < 2 ? '' : 'M' + a.map(function (v, i) { return dNum(x + w - (a.length - 1 - i) * w / (n - 1)) + ' ' + dNum(y + h - v * h); }).join('L'); }
  };
}
/** 七段数码管。返回一段路径，h 高，宽是高的一半，gap 两个字隔多远。空格 = 空着，小数点跟在字后面 */
var D_SEG = {0: 'abcdef', 1: 'bc', 2: 'abged', 3: 'abgcd', 4: 'fgbc', 5: 'afgcd', 6: 'afgedc', 7: 'abc', 8: 'abcdefg', 9: 'abcdfg', '-': 'g', N: 'ecg', P: 'abefg', R: 'eg', '*': 'abcdefg'};
function dSeg(text, x, y, h, gap) {
  var w = h / 2, t = h * 0.055, d = '', s = String(text);
  function H(X, Y) { d += 'M' + dPt([X + t * 1.2, Y]) + 'l' + dPt([t, -t]) + 'h' + dNum(w - t * 4.4) + 'l' + dPt([t, t]) + 'l' + dPt([-t, t]) + 'h' + dNum(-(w - t * 4.4)) + 'z'; }
  function U(X, Y) { d += 'M' + dPt([X, Y + t * 1.2]) + 'l' + dPt([t, t]) + 'v' + dNum(h / 2 - t * 4.4) + 'l' + dPt([-t, t]) + 'l' + dPt([-t, -t]) + 'v' + dNum(-(h / 2 - t * 4.4)) + 'z'; }
  for (var i = 0; i < s.length; i++) {
    var c = s[i], on = D_SEG[c] || '';
    if (c === '.') { d += 'M' + dPt([x - gap * 0.72, y + h - t]) + 'h' + dNum(t * 2) + 'v' + dNum(t * 2) + 'h' + dNum(-t * 2) + 'z'; continue; }
    if (c === ':') { d += [0.3, 0.7].map(function (k) { return 'M' + dPt([x, y + h * k - t]) + 'h' + dNum(t * 2) + 'v' + dNum(t * 2) + 'h' + dNum(-t * 2) + 'z'; }).join(''); x += t * 2 + gap; continue; }
    if (on.indexOf('a') >= 0) H(x, y); if (on.indexOf('g') >= 0) H(x, y + h / 2); if (on.indexOf('d') >= 0) H(x, y + h);
    if (on.indexOf('f') >= 0) U(x, y); if (on.indexOf('b') >= 0) U(x + w, y); if (on.indexOf('e') >= 0) U(x, y + h / 2); if (on.indexOf('c') >= 0) U(x + w, y + h / 2);
    x += w + gap;
  }
  return d;
}

/* ---- 舞台 ---- */

/** 一样东西，改了才真的去改 */
function Node1(el) { this.el = el; this.was = {}; }
Node1.prototype.a = function (k, v) { v = String(v); if (this.was[k] !== v) { this.was[k] = v; this.el.setAttribute(k, v); } return this; };
Node1.prototype.say = function (s) { s = String(s); if (this.was.$ !== s) { this.was.$ = s; this.el.textContent = s; } return this; };
Node1.prototype.css = function (k, v) { if (D_HI && k === 'willChange') return this; v = String(v); if (this.was['_' + k] !== v) { this.was['_' + k] = v; this.el.style[k] = v; } return this; };
/** 转 deg 度，挪 x y，放大 s（sy 另给竖着的） */
Node1.prototype.go = function (deg, x, y, s, sy) { return this.css('transform', (x || y ? 'translate(' + dNum(x || 0) + 'px,' + dNum(y || 0) + 'px)' : '') + (deg ? 'rotate(' + Math.round(deg * 100) / 100 + 'deg)' : '') + (s !== undefined && (s !== 1 || sy !== undefined) ? 'scale(' + Math.round(s * 1000) / 1000 + (sy === undefined ? '' : ',' + Math.round(sy * 1000) / 1000) + ')' : '')); };
Node1.prototype.fade = function (o) { return this.css('opacity', Math.round(dLim(o, 0, 1) * 50) / 50); };

/** 在 box 里摆一套仪表。ready 摆好了叫一声；返回的东西有 draw(v)、fit()、drop() */
function dashOpen(box, id, E, ready) {
  var me = {id: id, draw: function () { }, fit: function () { }, drop: function () { gone = true; root.remove(); }}, gone = false;
  var root = document.createElement('div'), mid = document.createElement('div');
  root.className = 'ds';
  root.innerHTML = '';
  mid.className = 'ds0';
  root.appendChild(mid);
  box.appendChild(root);
  me.fit = function () {
    var w = box.clientWidth, h = box.clientHeight, k = Math.min(h / 1000, w / 1500);
    me.k = k;
    me.w = w / k;
    mid.style.transform = 'translate(' + w / 2 + 'px,' + (h - 1000 * k) / 2 + 'px) scale(' + k + ')';
  };
  me.fit();
  function put(el, x, y, w, h) { el.style.cssText = 'left:' + x + 'px;top:' + y + 'px;width:' + w + 'px;height:' + h + 'px;'; mid.appendChild(el); return el; }
  var D = {
    /* w：一共看得见多宽。wide：两边露得出 ±1180，才画两翼的东西，不然只看见半截 */
    E: E, rev: dRev(E), kmh: dKmh(E), w: me.w, wide: me.w > 2360,
    /** 不动的图，x y 是它的正中间；o = {s 缩放, r 转多少度, a 透明度} */
    pic: function (name, x, y, o) {
      var s = D_IMG[name], el = s.cloneNode(), k = o && o.s || 1, w = s.naturalWidth * k, h = s.naturalHeight * k;
      put(el, x - w / 2, y - h / 2, w, h);
      if (o && o.r) el.style.transform = 'rotate(' + o.r + 'deg)';
      if (o && o.a) el.style.opacity = o.a;
      return new Node1(el);
    },
    /** 会动的图：图上的 (ox, oy) 钉在 (x, y)，绕着它转 */
    part: function (name, x, y, ox, oy, k) {
      var s = D_IMG[name], el = s.cloneNode();
      k = k || 1;
      put(el, x - ox * k, y - oy * k, s.naturalWidth * k, s.naturalHeight * k);
      el.style.transformOrigin = ox * k + 'px ' + oy * k + 'px';
      if (!D_HI) el.style.willChange = 'transform';
      return new Node1(el);
    },
    /** 一块矢量画，坐标还是舞台的。不给动态改 path 的整屏 SVG 加 will-change，避免高分屏/手机每帧重传巨型贴图卡顿闪烁 */
    svg: function (x, y, w, h, live) {
      var el = document.createElementNS(D_NS, 'svg');
      el.setAttribute('viewBox', x + ' ' + y + ' ' + w + ' ' + h);
      put(el, x, y, w, h);
      return {
        box: new Node1(el),
        add: function (html) { var t = document.createElementNS(D_NS, 'g'); t.innerHTML = html; el.appendChild(t); return new Node1(t); },
        el: function (tag, at) { var n = new Node1(document.createElementNS(D_NS, tag)); for (var k in at) n.a(k, at[k]); el.appendChild(n.el); return n; }
      };
    },
    /** 一块网页，放得下背景会滚的那种 */
    div: function (x, y, w, h, css) { var el = document.createElement('div'); put(el, x, y, w, h); el.style.cssText += D_HI && css ? css.replace(/will-change\s*:[^;]+;?/g, '') : (css || ''); return new Node1(el); }
  };
  dashLoad(id).then(function () {
    if (gone) return;
    root.style.background = LOOK[id].tone || '#000';
    var draw = LOOK[id].make(D);
    me.draw = function (v) { root.classList.toggle('off', !v.on); draw(v); };
    for (var n in D_IMG) if (LOOK[id].pics.indexOf(n) < 0) delete D_IMG[n];          // 换了主题，上一套的图不留着占内存
    root.classList.add('on');
    if (ready) ready(me);
  }).catch(function (e) { console.log('dash ' + id + ': ' + (e && e.stack || e)); });
  return me;
}

/** 把一套主题的代码、图、字体读进来，读过的不再读 */
function dashLoad(id) {
  return (LOOK[id] ? Promise.resolve() : new Promise(function (ok, no) {
    var s = document.createElement('script');
    s.src = 'dash/' + id + '.js';
    s.onload = ok;
    s.onerror = function () { no('读不到 ' + s.src); };
    document.head.appendChild(s);
  })).then(function () {
    var T = LOOK[id];
    return Promise.all(T.pics.map(function (n) {
      if (D_IMG[n]) return D_IMG[n].got;
      var i = D_IMG[n] = new Image();
      i.got = new Promise(function (ok, no) { i.onload = ok; i.onerror = function () { delete D_IMG[n]; no('读不到图 ' + n); }; });
      i.src = 'dash/' + n + '.webp';
      return i.got;
    }).concat((T.fonts || []).map(function (f) { return document.fonts.load('20px ' + f); })));
  });
}
