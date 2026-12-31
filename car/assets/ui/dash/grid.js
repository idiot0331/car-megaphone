/* 工业 */
LOOK.grid = {
  pics: ['grid-bg', 'grid-key0', 'grid-key1', 'grid-cap0', 'grid-cap1', 'grid-needle', 'grid-hole', 'grid-spot'], fonts: ['Mono'], tone: '#1b1916',
  make: function (D) {
    var E = D.E, R = D.rev, K = D.kmh, i, blow = E.turbo || E.blower;
    var WHITE = '#fff4de', INK = '#38332c', RED = '#ff3525', MARK = '#d62417', DIM = '#938d83';
    /** 字体里的 0 中间有个点，换成字母 O 就没有了 */
    function num(t) { return String(t).replace(/0/g, 'O'); }
    function word(x, y, t, z, f, a) { return '<text x="' + dNum(x) + '" y="' + dNum(y) + '" font-family="H" font-weight="700" font-size="' + (z || 26) + '" fill="' + (f || INK) + '"' + (a ? ' text-anchor="' + a + '"' : '') + '>' + t + '</text>'; }
    function mono(x, y, t, z, f, a) { return '<text x="' + dNum(x) + '" y="' + dNum(y) + '" font-family="Mono" font-size="' + z + '" fill="' + f + '" text-anchor="' + (a || 'middle') + '">' + num(t) + '</text>'; }
    /** 只在内容变了的时候才重算 */
    function memo(f) { var was; return function (x) { if (x !== was) { was = x; f(x); } }; }
    function tile(n) { return 'background:url("' + D_IMG[n].src + '") 0 0/18px 18px'; }

    D.pic('grid-bg', 0, 500);
    /* 窄屏上下会露出来：再接两条打了孔的面板 */
    [[-190, 189], [1001, 189]].forEach(function (b) {
      D.div(-1400, b[0], 2800, b[1], 'background:linear-gradient(#fbf8f0,#cfc8bb 4px,#c6bfb2 98%,#6d675d);border-radius:8px');
      D.div(-738, b[0] + 23, 1476, 144, tile('grid-hole'));
    });

    /* 不动的字 */
    var s = D.svg(-750, 0, 1500, 1000), t = '';
    t += word(-714, 64, E.name, 34) + word(-22, 64, E.brief, 26, INK, 'end') + word(-126, 344, '挡位', 26, INK, 'middle');
    ['换挡', '弹射', '回火', '断油'].forEach(function (n, k) { t += word(k % 2 ? -72 : -180, k > 1 ? 950 : 790, n, 26, INK, 'middle'); });
    s.add(t);
  
    /* 车速：三个大字，前面没用到的位置放一个很暗的 0 */
    var big = [126, 324, 522].map(function (x) { return D.svg(x - 98, 62, 196, 284, 1).el('text', {x: x, y: 334, 'text-anchor': 'middle', 'font-family': 'Mono', 'font-size': 356, fill: WHITE}); });
    var setKmh = memo(function (n) { var q = num(('00' + n).slice(-3)); big.forEach(function (b, k) { b.say(q.charAt(k)).a('fill', k === 2 || n >= (k ? 10 : 100) ? WHITE : '#1f1d1b'); }); });
    s.add('<path d="M40 362H608" stroke="#2a2826" stroke-width="8"/><path d="' + dRun(K.n + 1, function (k) { return 'M' + dNum(40 + 568 * k / K.n) + ' 372v7'; }) + '" stroke="' + DIM + '" stroke-width="2.5"/><rect x="644" y="62" width="72" height="92" rx="10" fill="' + MARK + '"/>' + word(680, 190, '挡', 26, DIM, 'middle') + mono(680, 334, 'km/h', 30, DIM));
    var fast = D.div(40, 358, 568, 8, 'background:' + WHITE + ';transform-origin:0 0;will-change:transform');
    var gear = D.svg(644, 62, 72, 92, 1).el('text', {x: 680, y: 137, 'text-anchor': 'middle', 'font-family': 'Mono', 'font-size': 80, fill: '#fff'});

    /* 转速：一把长尺子，底下一条亮带，红指针跟着走 */
    var SX = -410, SL = 1118, N = R.n * 10, cell = [], cr = Math.round(R.red / R.most * N), W1 = SL / N;
    function at(r) { return SX + SL * dLim(r / R.most, 0, 1); }
    for (i = 0; i < N; i++) cell.push('M' + dNum(SX + i * W1 + 1.4) + ' 514h' + dNum(W1 - 2.8) + 'v70h' + dNum(2.8 - W1) + 'z');
    s.add('<path d="' + cell.slice(0, cr).join('') + '" fill="#2b2927"/><path d="' + cell.slice(cr).join('') + '" fill="#4a1410"/><path d="' + dRun(N + 1, function (k) { return k % 10 ? 'M' + dNum(SX + k * W1) + ' ' + (k % 5 ? 498 : 492) + 'V508' : ''; }) + '" stroke="' + DIM + '" stroke-width="2"/><path d="' + dRun(R.n + 1, function (k) { return 'M' + dNum(SX + SL * k / R.n) + ' 484V508'; }) + '" stroke="' + WHITE + '" stroke-width="3"/><path d="M' + dNum(at(R.red)) + ' 594H708" stroke="' + RED + '" stroke-width="5"/>'
      + dRun(R.n + 1, function (k) { return mono(dLim(SX + SL * k / R.n, SX + 10, R.say(k).length > 1 ? 698 : 704), 474, R.say(k), 34, k * R.each >= R.red ? RED : WHITE); }) + mono(SX + 7, 610, R.unit, 26, DIM, 'start') + mono(-460, 598, 'r/min', 28, DIM, 'end'));
    /** 亮着的一整条，从小窗的左边推进来。每一格都一样，整格整格地推就对得上 */
    function strip(x, w, art) {
      var o = D.div(x, 514, w, 70, 'overflow:hidden'), a = document.createElement('div');
      a.style.cssText = 'position:absolute;left:0;top:0;width:' + w + 'px;height:70px;will-change:transform';
      a.innerHTML = '<svg viewBox="' + x + ' 514 ' + w + ' 70" style="position:absolute;left:0;top:0;width:' + w + 'px;height:70px">' + art + '</svg>';
      o.el.appendChild(a); a = new Node1(a);
      return function (n) { a.go(0, n * W1 - w, 0); };
    }
    var XR = SX + cr * W1, white = strip(SX, XR - SX, '<defs><linearGradient id="gra" x1="0" y1="514" x2="0" y2="584" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#fff"/><stop offset="1" stop-color="#f6dfb2"/></linearGradient></defs><path d="' + cell.slice(0, cr).join('') + '" fill="url(#gra)"/>'), red = strip(XR, 708 - XR, '<path d="' + cell.slice(cr).join('') + '" fill="' + RED + '"/>');
    /* 红指针，左边拖着一片光。一起走 */
    var needle = document.createElement('div'), pin = D_IMG['grid-needle'].cloneNode();
    needle.style.cssText = 'position:absolute;left:0;top:0;width:1260px;height:170px;will-change:transform'; pin.style.cssText = 'position:absolute;left:1130px;top:0;width:60px;height:170px;max-width:none';
    needle.innerHTML = '<svg viewBox="-1160 0 1260 170" style="position:absolute;left:0;top:0;width:1260px;height:170px"><defs><linearGradient id="grh" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#ffeccb" stop-opacity="0"/><stop offset=".62" stop-color="#ffeccb" stop-opacity=".22"/><stop offset="1" stop-color="#ffeccb" stop-opacity="0"/></linearGradient><radialGradient id="gri" gradientUnits="userSpaceOnUse" cx="0" cy="0" r="1" gradientTransform="translate(0 105) scale(90 100)"><stop offset="0" stop-color="#ffeccb" stop-opacity=".22"/><stop offset="1" stop-color="#ffeccb" stop-opacity="0"/></radialGradient></defs><path d="M-1160 0H0V170H-1160z" fill="url(#grh)"/><path d="M0 0H100V170H0z" fill="url(#gri)"/></svg>';
    needle.appendChild(pin); D.div(-430, 442, 1158, 170, 'overflow:hidden').el.appendChild(needle); needle = new Node1(needle);
    var rpm = D.svg(-728, 470, 280, 90, 1).el('text', {x: -460, y: 548, 'text-anchor': 'end', 'font-family': 'Mono', 'font-size': 84, fill: WHITE}), setRpm = memo(function (n) { rpm.say(num(n)); });
    var top = D.svg(-10, 586, 20, 20, 1);
    top.add('<path d="M-8 604H8L0 590z" fill="' + WHITE + '"/>');

    /* 条表 */
    var ROW = ['油门', '刹车', blow ? (E.turbo ? '涡轮' : '增压') : '进气', 'G 值'], b = D.svg(28, 668, 322, 298, 1), l1 = b.el('path', {fill: WHITE, stroke: WHITE, 'stroke-width': 8, 'stroke-opacity': 0.14}), l2 = b.el('path', {fill: RED, stroke: RED, 'stroke-width': 8, 'stroke-opacity': 0.2});
    s.add(ROW.map(function (n, k) { return word(72 + k * 78, 960, n, 26, '#c9c2b6', 'middle'); }).join(''));
    function bars(k, p, q) { var o = ''; for (; p < q; p++) o += 'M' + (45 + k * 78) + ' ' + dNum(915.6 - p * 17.8) + 'h54v12.4h-54z'; return o; }
    var setBar = memo(function (key) { var p = '', q = ''; key.split(',').forEach(function (n, k) { p += bars(k, 0, Math.min(n, 11)); q += bars(k, 11, n); }); l1.a('d', p); l2.a('d', q); });

    /* 液晶：没亮的笔画也有一点影子 */
    var LCD = [['峰值', '转'], ['零百', '秒'], ['极速', 'km/h'], ['里程', 'km'], ['用时', '']], row = function (k) { return 704 + k * 56; };
    s.add(LCD.map(function (r, k) { return word(424, row(k) + 10, r[0], 26, '#23261f') + (r[1].charAt(0) === 'k' ? mono(656, row(k) + 10, r[1], 26, '#23261f', 'start') : word(656, row(k) + 10, r[1], 26, '#23261f')) + '<path d="' + dSeg('88888', 490, row(k) - 18, 36, 12) + '" fill="#23261f" stroke="#23261f" stroke-width="2.4" opacity=".045"/>'; }).join('') + '<path d="' + [0, 1, 2, 3].map(function (k) { return 'M424 ' + (row(k) + 28) + 'H710'; }).join('') + '" stroke="#23261f" stroke-opacity=".22" stroke-width="1.5"/>');
    var d = D.svg(482, 676, 166, 284, 1), l = [[3, 4, 0.2], [0, 0, 0.94]].map(function (o) { return d.el('path', {fill: '#1a1d17', stroke: '#1a1d17', 'stroke-width': 2.4, opacity: o[2], transform: 'translate(' + o[0] + ' ' + o[1] + ')'}); });
    var seg = LCD.map(function (r, k) { var was, o; return function (x) { if (x !== was) { was = x; o = dSeg(x, 640 - (x.replace(/[.:]/g, '').length + (x.indexOf(':') >= 0 ? 0.53 : 0)) * 30, row(k) - 18, 36, 12); } return o; }; });
    var setLcd = memo(function (key) { var o = key.split('|').map(function (x, k) { return seg[k](x); }).join(''); l[0].a('d', o); l[1].a('d', o); });

    /* 点阵屏里的路 */
    var P = 13.4, COL = 33, LINE = 22, dot = [], m = D.svg(-730, 666, 452, 302, 1), turn = 0, was = 0;
    var lo = m.el('path', {stroke: '#625b51', 'stroke-width': 8.8, 'stroke-linecap': 'round'}), hi = [[15, 0.13], [9.6, 1]].map(function (w) { return m.el('path', {stroke: WHITE, 'stroke-width': w[0], 'stroke-opacity': w[1], 'stroke-linecap': 'round'}); }), re = [[15, 0.16], [9.6, 1]].map(function (w) { return m.el('path', {stroke: RED, 'stroke-width': w[0], 'stroke-opacity': w[1], 'stroke-linecap': 'round'}); });
    for (i = 0; i < LINE * COL; i++) dot.push('M' + dNum(-504 + (i % COL - 16) * P) + ' ' + dNum(817 + (Math.floor(i / COL) - 10.5) * P) + 'h.01');
    function road(v) {
      var r = dRoad({x: 0, y: 0, f: 250, eye: 4.2, near: 4, far: 130}, v), w = '', q = '', g = '', j, k, z, y, c, h, m, p, n, sun;
      turn += dBend(v.way) * dLim(v.way - was, 0, 20) * 26; was = v.way; sun = Math.round(((24 - turn) % 66 + 82) % 66 - 16);
      for (j = 6; j < LINE; j++) {
        y = (j - 5.2) * P; z = 1050 / y; c = r.at(0, z)[0]; h = 3.9 * 250 / z; m = v.way + z;
        p = Math.round((c - h) / P) + 16; n = Math.round((c + h) / P) + 16; var side = j > 8 && Math.floor(m / 4) % 2, band = Math.floor(m / 9) % 2;
        for (k = 0; k < COL; k++) { var o = dot[j * COL + k]; if (k === p || k === n) { if (side) q += o; else w += o; } else if ((k < p || k > n) && band) g += o; }
        if (j > 7 && m % 12 < 5) { k = Math.round(c / P) + 16; if (k >= 0 && k < COL) w += dot[j * COL + k]; }
      }
      for (k = 0; k < COL; k++) { h = 1.5 + 0.9 * Math.sin((k + turn) * 0.31) + 0.7 * Math.sin((k + turn) * 0.83 + 1); for (j = 0; j < h; j++) g += dot[(5 - j) * COL + k]; for (; j < 6; j++) if (Math.hypot(k - sun, j - 2.6) < 2.75) q += dot[(5 - j) * COL + k]; }
      lo.a('d', g); hi[0].a('d', w); hi[1].a('d', w); re[0].a('d', q); re[1].a('d', q);
    }

    /* 喇叭孔里的光：一圈一层，只调亮度 */
    var glow = D.div(-804, -54, 600, 600, 'background:radial-gradient(closest-side,rgba(255,40,22,.50),rgba(255,40,22,.30) 40%,rgba(255,40,22,.08) 70%,rgba(255,40,22,0));will-change:opacity').fade(0), ring = [], wave = 0, odd = 0;
    for (i = 0; i < 9; i++) {
      var g = D.svg(-664, 86, 320, 320, 1), h = '', n = i * 6 || 1;
      for (var j = 0; j < n; j++) h += 'M' + dPt(dAt(-504, 246, i * 16.6, 360 * j / n)) + 'h.01';
      g.add([[17, RED, 0.16], [13, RED, 0.3], [10.6, '#f02c1b', 1], [5, '#ffb09b', 0.9]].map(function (w) { return '<path d="' + h + '" stroke="' + w[1] + '" stroke-width="' + w[0] + '" stroke-opacity="' + w[2] + '" stroke-linecap="round"/>'; }).join(''));
      ring.push(g.box.fade(0));
    }

    /* 旋钮：红线指着现在的挡 */
    var G = Math.max(1, E.gears), mark = [], from = -135;
    s.add('<path d="' + dTicks(-126, 212, 83, 89, -135, 135, G) + '" stroke="' + INK + '" stroke-width="2.5"/>');
    for (i = 0; i <= G; i++) { var p = dAt(-126, 212, 105, -135 + 270 * i / G); mark.push(s.el('text', {x: dNum(p[0]), y: dNum(p[1] + 10), 'text-anchor': 'middle', 'font-family': 'Mono', 'font-size': 28, fill: INK}).say(i || 'N')); }
    var hand = D.svg(-183, 155, 114, 114, 1);
    hand.add('<rect x="-130.5" y="160" width="9" height="36" rx="4" fill="#5d0f08"/><rect x="-129.5" y="161.5" width="7.5" height="34" rx="3.5" fill="#e6291a"/>');

    /* 按键：换挡 弹射 回火 断油 */
    var lit = [[-180, 714, 0], [-72, 714, 0], [-180, 874, 1], [-72, 874, 1]].map(function (k) { return D.part('grid-key' + k[2], k[0], k[1], 75, 75).fade(0); }), hold = [0, 0, 0, 0];

    var wing = D.w > 1700 && wings();
    /** 两翼：推子、转盘、指针表、散热口、一排排喇叭孔 */
    function wings() {
      var s = D.svg(-1400, 0, 2800, 1000), t = '';
      [-1039, -869].forEach(function (x, k) {
        for (i = 0; i <= 20; i++) t += '<path d="M' + (x - 48) + ' ' + (150 + i * 32.5) + 'h' + (i % 5 ? -11 : -22) + 'M' + (x + 48) + ' ' + (150 + i * 32.5) + 'h' + (i % 5 ? 11 : 22) + '" stroke="' + INK + '" stroke-width="' + (i % 5 ? 2 : 3) + '"/>';
        t += word(x, 926, k ? '刹车' : '油门', 28, INK, 'middle');
      });
      s.add(t + word(954, 594, '负荷', 26, INK, 'middle') + mono(828, 594, 0, 26, INK) + mono(954, 479, 50, 26, INK) + mono(1079, 594, 100, 26, MARK));
      /* 转盘上转的部分 */
      var spin = D.svg(794, 50, 320, 320, 1);
      spin.add('<circle cx="954" cy="210" r="149" fill="none" stroke="#1e1c1a" stroke-width="7" stroke-dasharray="13 26.01"/><circle cx="954" cy="210" r="138" fill="none" stroke="#1e1c1a" stroke-width="7" stroke-dasharray="7 29.13"/><circle cx="954" cy="210" r="45" fill="' + MARK + '"/><circle cx="954" cy="210" r="35" fill="none" stroke="#fff" stroke-opacity=".8" stroke-width="2"/><path d="M954 210L940 171A41 41 0 0 1 968 171z" fill="#fff4e4"/>');
      s = D.svg(794, 50, 320, 320);
      s.add('<circle cx="954" cy="210" r="9" fill="#2a2826"/><circle cx="953" cy="208.5" r="6.5" fill="#d9d7d2"/><circle cx="951.6" cy="206.6" r="2.6" fill="#fff"/>');
      /* 指针表 */
      var hand = document.createElement('div');
      hand.style.cssText = 'position:absolute;left:150.3px;top:50px;width:3.4px;height:180px;background:' + MARK + ';box-shadow:4px 6px 3px rgba(60,40,10,.35);transform-origin:1.7px 198px;will-change:transform';
      D.div(802, 442, 304, 170, 'overflow:hidden').el.appendChild(hand); hand = new Node1(hand);
      /* 散热口里的光 */
      var vent = D.svg(792, 658, 324, 318, 1);
      vent.add('<defs><linearGradient id="grv" x1="798" y1="0" x2="1110" y2="0" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#ff2a18" stop-opacity=".25"/><stop offset=".5" stop-color="#ff4a30"/><stop offset="1" stop-color="#ff2a18" stop-opacity=".25"/></linearGradient></defs>' + dRun(11, function (k) { return '<rect x="800" y="' + (672 + k * 28) + '" width="308" height="10" rx="5" fill="url(#grv)"/>'; }));
      /* 一排排的孔，从底下往上亮 */
      var tower = [];
      [-1370, 1190].forEach(function (x) {
        D.div(x, 23, 180, 954, tile('grid-hole'));
        for (i = 0; i < 5; i++) tower.push(rise(x + i * 36));
      });
      function rise(x) {
        var o = D.div(x, 23, 36, 954, 'overflow:hidden'), a = document.createElement('div');
        a.style.cssText = 'position:absolute;left:0;top:0;width:36px;height:954px;will-change:transform;' + tile('grid-spot');
        o.el.appendChild(a); a = new Node1(a);
        return function (n) { a.go(0, 0, 954 - n * 18); };
      }
      var cap = [D.part('grid-cap0', -1039, 800, 75, 61), D.part('grid-cap1', -869, 800, 75, 61)], deg = 0, load = 0, high = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
      return function (v, f, turn2) {
        cap[0].go(0, 0, -650 * dLim(v.gas, 0, 1)); cap[1].go(0, 0, -650 * dLim(v.brake, 0, 1));
        deg = (deg + (v.on ? 390 * f * v.dt : 0)) % 360; spin.box.go(deg);
        load += ((v.on ? v.load : 0) - load) * 0.16; hand.go(-40 + 0.8 * dLim(load, 0, 100));
        vent.box.fade(Math.round(Math.max(v.flash, f * v.load / 100) * 16) / 16);
        if (!turn2) return;
        for (var k = 0; k < 10; k++) { var want = v.on ? 50 * f * (0.4 + 0.6 * v.load / 100) * (0.7 + 0.3 * Math.sin(v.t * (7 + k % 5 * 1.9) + k * 1.9)) : 0; high[k] = Math.max(want, high[k] - 3); tower[k](Math.round(high[k])); }
      };
    }

    /** 点阵、液晶、两边的孔不用每一帧都改，隔 gap 秒一次，错开来做 */
    var when = [];
    function due(k, t, gap) { if (t < when[k] && t > when[k] - 1) return false; when[k] = t + gap + (when[k] === undefined ? k * 0.017 : 0); return true; }

    /* 玻璃上的反光 */
    var u = D.svg(-750, 0, 1500, 1000);
    u.add('<defs><linearGradient id="grg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".10"/><stop offset="1" stop-color="#fff" stop-opacity=".015"/></linearGradient></defs><path d="M28 34H400L250 386H28zM-728 442H-250L-330 612H-728zM-728 668H-480L-610 966H-728zM28 668H210L80 966H28zM406 668H600L470 966H406z" fill="url(#grg)"/>');

    return function (v) {
      var f = dLim(v.rpm / R.most, 0, 1), k, x;
      setKmh(v.spd);
      fast.go(0, 0, 0, Math.max(0.001, dLim(v.kmh / K.most, 0, 1)), 1);
      gear.say(dGear(v)); setRpm(v.num); rpm.a('fill', v.cut || v.rpm >= R.red ? RED : WHITE);
      x = Math.round(f * N); white(Math.min(x, cr)); red(Math.max(x - cr, 0)); needle.go(0, SX + SL * f - 730, 0); top.box.go(0, at(v.peak), 0);
      setBar([v.gas, v.brake, (blow ? v.boost : v.load) / 100, Math.hypot(v.g, v.lat) / 1.5].map(function (n) { return Math.round(dLim(n, 0, 1) * 14); }).join());
      if (due(0, v.t, 0.045)) road(v);
      if (due(1, v.t, 0.09)) setLcd([Math.round(v.peak), v.best ? v.best.toFixed(1) : '-.-', Math.round(v.top), (v.dist / 1000).toFixed(2), Math.floor(v.run / 60) + ':' + ('0' + Math.floor(v.run % 60)).slice(-2)].join('|'));

      /* 声音从中间往外一圈圈传 */
      var up = v.on ? 1.1 + 8.4 * f * (0.45 + 0.55 * v.load / 100) : 0;
      wave += v.dt * (4 + 9 * f);
      odd = 1 - odd;
      for (k = odd; k < 9; k += 2) ring[k].fade(Math.max(dLim(up - k, 0, 1) * (0.7 + 0.3 * Math.sin(wave - k * 0.95)), v.flash * (0.3 + k * 0.08)));
      if (odd) glow.fade(Math.round(Math.max(up / 9.5 * (0.5 + 0.5 * f) - 0.08, v.flash * 0.8) * 20) / 20);

      /* 旋钮拧过去 */
      var g = dLim(v.gear, 0, G), to = -135 + 270 * g / G;
      from += (to - from) * 0.28; hand.box.go(from);
      for (k = 0; k <= G; k++) mark[k].a('fill', k === g ? MARK : INK);

      [v.shift, v.launch, v.flash > 0.08, v.cut].forEach(function (on, j) { hold[j] = on ? 0.3 : Math.max(0, hold[j] - v.dt); lit[j].fade(hold[j] > 0 ? (j === 3 ? v.beat : 1) : 0); });
      if (wing) wing(v, f, due(2, v.t, 0.045));
    };
  }
};
