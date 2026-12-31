/* 像素。一格 5 个单位，图和字都对着格子 */
LOOK.pixel = {
  pics: ['pixel-sky', 'pixel-dusk', 'pixel-sun', 'pixel-low', 'pixel-cloud', 'pixel-cloud2', 'pixel-far', 'pixel-far2', 'pixel-mid', 'pixel-mid2', 'pixel-land', 'pixel-land2', 'pixel-soil', 'pixel-soil2', 'pixel-car', 'pixel-wheel', 'pixel-dog', 'pixel-scarf',
    'pixel-nut', 'pixel-bird', 'pixel-puff', 'pixel-dust', 'pixel-flame', 'pixel-spark', 'pixel-oh', 'pixel-shade', 'pixel-beam', 'pixel-stop', 'pixel-rush'],
  fonts: [], tone: '#1a1840',
  make: function (D) {
    var E = D.E, R = D.rev, K = D.kmh, U = 5, INK = '#1b1636', V = Math.min(1400, Math.max(820, Math.ceil(D.w / 2 / U + 16) * U)), i;          // V：看得见的一半多宽，再宽的不画，省内存
    function near(a, b, k) { return a + (b - a) * dLim(k, 0, 1); }
    function snap(x) { return Math.round(x / U) * U; }
    function into(box, p) { p.css('position', 'absolute'); box.el.appendChild(p.el); return p; }

    /* ---- 一层层的景：去掉 55+ 个冗余 will-change 合成层，傍晚层白天隐藏，避免高分屏手机挤爆 WebView GPU 瓦片缓存 ---- */
    var dark = [];
    function night(p) { p.fade(0).css('display', 'none'); dark.push(p); return p; }
    function bg(n, w, h, x) { var a = 'url(dash/pixel-' + n + '.webp) ', b = ' 0/' + w * U + 'px ' + h * U + 'px repeat'; x = x || 0; return 'background:' + a + x + 'px' + b + ',' + a + (x - 1) + 'px' + b + ';image-rendering:pixelated;'; }          // 垫一张错开 1 的，接缝不露白
    function band(n, w, h, y) { var b = D.div(-V, y, 2 * V + w * U, h * U, bg(n, w, h)); b.loop = w * U; night(into(b, D.div(0, 0, 2 * V + w * U, h * U, bg(n + '2', w, h)))); return b; }
    function roll(b, x) { b.go(0, -Math.round(((x % b.loop) + b.loop) % b.loop), 0); }
    D.div(-V, -500, 2 * V, 501, 'background:#2a62cb'); night(D.div(-V, -500, 2 * V, 501, 'background:#17103c'));
    D.div(-V, 0, 2 * V, 800, bg('sky', 560, 160, V - 1400)); night(D.div(-V, 0, 2 * V, 800, bg('dusk', 560, 160, V - 1400)));
    function sprite(n, x, y, ox, oy) {
      var s = D_IMG['pixel-' + n], el = s.cloneNode(), w = s.naturalWidth * U, h = s.naturalHeight * U;
      el.style.cssText = 'position:absolute;left:' + (x - ox * U) + 'px;top:' + (y - oy * U) + 'px;width:' + w + 'px;height:' + h + 'px;max-width:none;transform-origin:' + ox * U + 'px ' + oy * U + 'px;image-rendering:pixelated';
      var node = D.div(0, 0, 0, 0); node.el.parentNode.replaceChild(el, node.el);
      return new Node1(el);
    }
    function part(n, x, y, ox, oy) { return sprite(n, x, y, ox, oy); }
    /** 一条里切一格出来：框不动，里面的图一格格挪 */
    function film(n, x, y, many, down) {
      var im = D_IMG['pixel-' + n], w = im.naturalWidth * U / (down ? 1 : many), h = im.naturalHeight * U / (down ? many : 1), f = {box: D.div(x, y, w, h, 'overflow:hidden')}, p = into(f.box, sprite(n, 0, 0, 0, 0));
      f.at = function (i) { p.go(0, down ? 0 : -i * w, down ? -i * h : 0); return f; };
      return f;
    }
    var sun = part('sun', 300, 330, 25, 25), low = part('low', 300, 330, 42, 42), cloud = band('cloud', 640, 100, 10), birds = [[-420, 545], [-300, 520], [560, 500]].map(function (b) { return [film('bird', 0, 0, 3), b[0], b[1]]; });
    var far = band('far', 560, 74, 400), mid = band('mid', 480, 66, 485), land = band('land', 560, 104, 480);
    /* 窄屏下面多出来的土 */
    into(land, D.div(0, 520, 2 * V + 2800, 400, bg('soil', 64, 32))); night(into(land, D.div(0, 520, 2 * V + 2800, 400, bg('soil2', 64, 32))));
    var rush = [540, 600, 655, 705].map(function (y) { return part('rush', 0, y, 0, 0); });

    /* ---- 小车：都装在一个盒子里，盒子的原点是车底正中间 ---- */
    var CX = -20, CY = 785, NOSE = 165;
    /* 金螺母：车头左边的看不见，像被吃掉了 */
    var bag = D.div(CX + NOSE, 380, V - CX - NOSE, 420, 'overflow:hidden'), nuts = [[318, 28], [36, 14]].map(function (n) { var f = film('nut', 0, 0, 4, true); into(bag, f.box); return {f: f, x: n[0], y: 780 - (n[1] + 32) * U - 380}; });
    var shade = part('shade', CX, CY + 2, 36, 3), car = D.div(CX, CY, 1, 1);
    function smoke(n) { return function () { var f = film(n, 0, 0, 5); into(car, f.box); return f; }; }
    var puffs = [0, 1, 2, 3].map(smoke('puff')), dust = [0, 1, 2].map(smoke('dust'));
    var beam = into(car, part('beam', 28 * U, -24 * U, 0, 0)), flame = film('flame', -65 * U, -13 * U, 4); into(car, flame.box);
    var hull = into(car, D.div(0, 0, 1, 1)), scarf = film('scarf', -22 * U, -25 * U, 4); into(hull, part('car', 0, 0, 37, 42)); into(hull, scarf.box);
    var stop = into(hull, part('stop', -27 * U, -15 * U, 7, 6)); var dog = film('dog', -11 * U, -33 * U, 3); into(hull, dog.box); var oh = into(hull, part('oh', 6 * U, -34 * U, 2, 21));
    var wheel = film('wheel', -28 * U, -17 * U, 5); into(car, wheel.box);
    var spark = film('spark', 0, 0, 4), glint = 9, was = [9, 9];

    /* ---- 字：一格格拼出来的 ---- */
    var BIG = {
      0: '.#######./#########/###...###/###...###/###...###/###...###/###...###/###...###/###...###/###...###/###...###/#########/.#######.', 1: '...###/..####/.#####/.#####/...###/...###/...###/...###/...###/...###/...###/...###/...###',
      2: '.#######./#########/###...###/###...###/......###/.....####/...#####./..#####../.####..../####...../###....../#########/#########', 3: '.#######./#########/###...###/......###/......###/..######./..######./......###/......###/......###/###...###/#########/.#######.',
      4: '.....###./....####./...#####./..######./.###.###./###..###./###..###./#########/#########/.....###./.....###./.....###./.....###.', 5: '#########/#########/###....../###....../########./#########/......###/......###/......###/......###/###...###/#########/.#######.',
      6: '.#######./#########/###...###/###....../###....../########./#########/###...###/###...###/###...###/###...###/#########/.#######.', 7: '#########/#########/......###/......###/.....###./.....###./....###../....###../...###.../...###.../...###.../...###.../...###...',
      8: '.#######./#########/###...###/###...###/###...###/.#######./.#######./###...###/###...###/###...###/###...###/#########/.#######.', 9: '.#######./#########/###...###/###...###/###...###/#########/.########/......###/......###/......###/###...###/#########/.#######.',
      N: '###...###/####..###/#####.###/#########/#########/###.#####/###..####/###...###/###...###/###...###/###...###/###...###/###...###',
      P: '########./#########/###...###/###...###/###...###/#########/########./###....../###....../###....../###....../###....../###......', R: '########./#########/###...###/###...###/###...###/#########/########./###.###../###.####./###..###./###..####/###...###/###...###'
    }, SMALL = {
      0: '.####./##..##/##..##/##..##/##..##/##..##/##..##/.####.', 1: '..##/.###/####/..##/..##/..##/..##/..##', 2: '.####./##..##/....##/...##./..##../.##.../##..../######', 3: '.####./##..##/....##/..###./....##/....##/##..##/.####.', 4: '...##./..###./.####./##.##./##.##./######/...##./...##.',
      5: '######/##..../##..../#####./....##/....##/##..##/.####.', 6: '.####./##..##/##..../#####./##..##/##..##/##..##/.####.', 7: '######/....##/....##/...##./...##./..##../..##../..##..', 8: '.####./##..##/##..##/.####./##..##/##..##/##..##/.####.', 9: '.####./##..##/##..##/##..##/.#####/....##/##..##/.####.',
      '.': '../../../../../../##/##', ':': '../##/##/../../##/##/..', '-': '..../..../..../####/####/..../..../....', '/': '....##/....##/...##./...##./..##../..##../.##.../.##...', 'x': '....../....../##..##/.####./..##../.####./##..##/......', ' ': '.../.../.../.../.../.../.../...',
      k: '##..../##..../##..##/##.##./####../#####./##.##./##..##', m: '......../......../#######./##.##.##/##.##.##/##.##.##/##.##.##/##.##.##', h: '##..../##..../#####./##..##/##..##/##..##/##..##/##..##', r: '...../...../##.##/#####/###../##.../##.../##...', i: '##/../##/##/##/##/##/##', n: '....../....../#####./##..##/##..##/##..##/##..##/##..##', s: '....../....../.#####/##..../.####./....##/#####./......', G: '.####./##..##/##..../##.###/##..##/##..##/##..##/.####.', z: '....../....../######/...##./..##../.##.../######/......'
    };
    /** 放大一倍，斜的地方补圆 */
    function twice(s) {
      var L = s.split('/'), out = [];
      function p(x, y) { return L[y] && L[y][x] === '#' ? '#' : '.'; }
      L.forEach(function (l, y) { var a = '', b = ''; for (var x = 0; x < l.length; x++) { var o = p(x, y), u = p(x, y - 1), r = p(x + 1, y), e = p(x - 1, y), d = p(x, y + 1); a += (e === u && e !== d && u !== r ? u : o) + (u === r && u !== e && r !== d ? r : o); b += (d === e && d !== r && e !== u ? e : o) + (r === d && r !== u && d !== e ? d : o); } out.push(a, b); });
      return out.join('/');
    }
    /** 一个字的路径，从左上角起；几行一样的并成一块 */
    function carve(s) {
      var L = s.split('/'), seen = {}, d = '', px = 0, py = 0;
      L.forEach(function (l, y) { for (var x = 0; x < l.length; x++) {
        if (l[x] !== '#' || seen[x + ' ' + y]) continue;
        var w = 1, h = 1, k;
        while (l[x + w] === '#') w++;
        for (var more = true; more && L[y + h];) { for (k = -1; k <= w; k++) if ((L[y + h][x + k] === '#') !== (k >= 0 && k < w)) more = false; if (more) { for (k = 0; k < w; k++) seen[x + k + ' ' + (y + h)] = 1; h++; } }
        d += 'm' + (x - px) * U + ' ' + (y - py) * U + 'h' + w * U + 'v' + h * U + 'h' + -w * U + 'z'; px = x; py = y; x += w;
      } });
      return {d: d, w: L[0].length * U};
    }
    var HUGE = {}, c;
    for (c in BIG) { HUGE[c] = carve(twice(BIG[c])); BIG[c] = carve(BIG[c]); }
    for (c in SMALL) SMALL[c] = carve(SMALL[c]);
    /** 一行字的路径。way: 0 从 x 往右排，1 以 x 为中间，2 排到 x 为止 */
    function write(F, s, x, y, way) {
      var w = -U, d = '', i;
      for (i = 0; i < s.length; i++) w += F[s[i]].w + U;
      x = snap(way ? x - w / (way === 1 ? 2 : 1) : x);
      for (i = 0; i < s.length; i++) { d += 'M' + x + ' ' + y + F[s[i]].d; x += F[s[i]].w + U; }
      return d;
    }
    /** 会变的一行字，给几个路径就一起改（描边、影子） */
    function line(F, x, y, way, on) { var old; return function (s) { if (s === old) return; old = s; var d = write(F, s, x, y, way); on.forEach(function (n) { n.a('d', d); }); }; }
    function crisp(s) { s.box.a('shape-rendering', 'crispEdges'); return s; }

    /* ---- 窗口 ---- */
    function oct(x, y, w, h, n) { function run(s) { return dRun(n, function () { return s; }); } var k = n * U; return 'M' + (x + k) + ' ' + y + 'H' + (x + w - k) + run('v5h5') + 'V' + (y + h - k) + run('h-5v5') + 'H' + (x + k) + run('v-5h-5') + 'V' + (y + k) + run('h5v-5') + 'z'; }
    function win(x, y, w, h) {
      return '<path d="' + oct(x - 5, y, w + 10, h + 15, 2) + '" fill="#0c0922" fill-opacity=".3"/><path d="' + oct(x - 10, y - 10, w + 20, h + 20, 2) + '" fill="' + INK + '"/><path d="' + oct(x - 5, y - 5, w + 10, h + 10, 1) + '" fill="#c9b8d6"/><path d="' + oct(x - 5, y - 5, w + 5, h + 5, 1) + '" fill="#fff6dd"/><path d="' + oct(x, y, w, h, 1) + '" fill="' + INK + '"/>'
        + '<path d="' + oct(x + 5, y + 5, w - 10, h - 10, 1) + '" fill="#272d66"/><path d="M' + (x + 10) + ' ' + (y + 5) + 'h' + (w - 20) + 'v5h-' + (w - 20) + 'z" fill="#4a55a0"/><path d="M' + (x + 10) + ' ' + (y + h - 10) + 'h' + (w - 20) + 'v5h-' + (w - 20) + 'z" fill="#1f2350"/>';
    }
    function word(x, y, t, way, color, size) { return '<text x="' + x + '" y="' + y + '" font-family="H" font-weight="700" font-size="' + (size || 28) + '" text-anchor="' + (way || 'start') + '" fill="' + (color || '#ffe9ad') + '">' + t + '</text>'; }
    var hud = crisp(D.svg(-1200, 0, 2400, 1000)), blow = E.turbo || E.blower, WHITE = {fill: '#fff'};
    function pane(x, y, w, h) { return crisp(D.svg(x, y, w, h, 1)); }          // 会变的东西各放一小块，改一处只重画一处
    hud.add(win(-745, 30, 1490, 225) + win(-745, 290, 200, 180) + win(455, 290, 290, 180) + win(-745, 905, 290, 70) + win(-165, 905, 330, 70) + win(455, 905, 290, 70)
      + word(-703, 370, '挡', 'middle') + word(-703, 408, '位', 'middle') + word(475, 355, '油门') + word(475, 430, blow ? (E.turbo ? '涡轮' : '增压') : '进气') + word(-725, 951, '峰值') + word(-145, 951, '里程') + word(475, 951, '零百')
      + '<text x="-270" y="90" font-family="H" font-weight="700" font-size="36" fill="#fff">' + E.name + '<tspan dx="22" font-size="28" fill="#ffe9ad">' + E.brief + '</tspan></text>'
      + '<path d="' + write(SMALL, 'x' + R.by, 725, 42, 2) + write(SMALL, 'r/min', -470, 70, 0) + '" fill="#aeb8ee"/>');

    /* ---- 转速：一格一格的能量条，越往右越高 ---- */
    var per = [0, 0, 0, 0, 9, 8, 7, 6, 5, 5, 4, 4][R.n] || 4, N = R.n * per, pitch = Math.floor(284 / N) * U, BX = snap(-N * pitch / 2), BW = N * pitch, BY = 185;
    function tall(i) { return Math.round(8 + 12 * i / (N - 1)) * U; }
    function cells(tone) { return dRun(N, function (i) { var h = tall(i), x = BX + i * pitch, y = BY - h, w = pitch - U, c = tone((i + 0.5) / N * R.most); return '<path d="M' + x + ' ' + y + 'h' + w + 'v' + h + 'h-' + w + 'z" fill="' + c[0] + '"/><path d="M' + x + ' ' + y + 'h' + w + 'v5h-' + (w - 5) + 'v' + (h - 10) + 'h-5z" fill="' + c[1] + '"/><path d="M' + (x + w - 5) + ' ' + (y + 5) + 'h5v' + (h - 5) + 'h-' + w + 'v-5h' + (w - 5) + 'z" fill="' + c[2] + '"/>'; }); }
    hud.add(cells(function (q) { return q > R.red ? ['#57295f', '#74386f', '#431f50'] : ['#363f80', '#4853a0', '#2b3269']; })
      + dRun(R.n + 1, function (i) { return '<path d="' + write(SMALL, R.say(i), i ? i < R.n ? BX + i * per * pitch - 2.5 : BX + BW - 5 : BX, 205, i ? i < R.n ? 1 : 2 : 0) + '" fill="' + (i * R.each >= R.red ? '#ff7a93' : '#ffffff') + '"/>'; }));
    var gate = D.div(BX, 80, BW, 110, 'overflow:hidden'), back = into(gate, D.div(0, 0, BW, 110)), lit = crisp(D.svg(BX, 80, BW, 110));
    into(back, lit.box).css('left', '0px').css('top', '0px');
    lit.add(cells(function (q) { return q > R.red ? ['#ff4f72', '#ffb0bd', '#b92a5c'] : q > R.red * 0.72 ? ['#ffd34a', '#fff6b4', '#d08f2f'] : ['#3fd99b', '#c0ffd6', '#1f9a83']; }));
    /* 顶到红线：红格子更亮，窗口的边跟着发红 */
    var alarm = pane(-760, 20, 1520, 250);
    alarm.add('<path d="' + oct(-750, 25, 1500, 235, 1) + oct(-745, 30, 1490, 225, 1) + '" fill="#ff5c7c" fill-rule="evenodd"/><path d="' + dRun(N, function (i) { return (i + 0.5) / N * R.most > R.red ? 'M' + (BX + i * pitch) + ' ' + (BY - tall(i)) + 'h' + (pitch - U) + 'v' + tall(i) + 'h-' + (pitch - U) + 'z' : ''; }) + '" fill="#ff9db0" fill-opacity=".8"/>');
    alarm.box.fade(0);
    var tp = pane(-745, 40, 1490, 165), top = tp.el('path', {fill: '#ffe06a'}), topAt = -1, rpm = line(BIG, -485, 42, 2, [tp.el('path', WHITE)]);
    var arrow = pane(-10, 190, 25, 10); arrow.add('<path d="M0 190h5v5h5v5h-15v-5h5z" fill="#ffe06a"/>');

    /* ---- 车速、挡位、油门、几个数 ---- */
    var sp = pane(-200, 270, 400, 230), unit = write(SMALL, 'km/h', 0, 445, 1);
    sp.add('<defs><linearGradient id="pixel-n" x1="0" y1="290" x2="0" y2="420" gradientUnits="userSpaceOnUse"><stop offset=".385" stop-color="#fff"/><stop offset=".385" stop-color="#fff1b5"/><stop offset=".73" stop-color="#fff1b5"/><stop offset=".73" stop-color="#ffd05e"/></linearGradient></defs>');
    var kmh = line(HUGE, 0, 290, 1, [sp.el('path', {fill: INK, stroke: INK, 'stroke-width': 20, transform: 'translate(0 10)'}), sp.el('path', {fill: INK, stroke: INK, 'stroke-width': 20}), sp.el('path', {fill: 'url(#pixel-n)'})]);
    hud.add('<path d="' + unit + '" fill="' + INK + '" stroke="' + INK + '" stroke-width="10" transform="translate(0 5)"/><path d="' + unit + '" fill="' + INK + '" stroke="' + INK + '" stroke-width="10"/><path d="' + unit + '" fill="#fff"/>');
    function value(F, x, y, way, w) { return line(F, x, y, way, [pane(way === 2 ? x - w : x, y - U, w, 50).el('path', WHITE)]); }
    var peak = value(SMALL, -475, 920, 2, 180), gone = value(SMALL, 145, 920, 2, 230), best = value(SMALL, 725, 920, 2, 180);
    var gs = pane(-680, 285, 130, 185), gear = line(HUGE, -607, 315, 1, [gs.el('path', {fill: '#8fe8ff'})]), gearWas = '', pop = 0;
    /** 十格的小条 */
    function bar(x, y, colors) {
      hud.add('<path d="' + dRun(10, function (i) { return 'M' + (x + i * 20) + ' ' + y + 'h15v40h-15z'; }) + '" fill="#363f80"/>');
      var q = pane(x, y, 200, 40), a = q.el('path', {fill: colors[0]}), b = q.el('path', {fill: colors[1]}), old = -1;
      return function (k) { k = Math.round(dLim(k, 0, 1) * 10); if (k === old) return; old = k; a.a('d', dRun(k, function (i) { return 'M' + (x + i * 20) + ' ' + y + 'h15v40h-15z'; })); b.a('d', dRun(k, function (i) { return 'M' + (x + i * 20) + ' ' + y + 'h15v5h-15z'; })); };
    }
    var gas = bar(540, 325, ['#3fd99b', '#c0ffd6']), air = bar(540, 400, ['#5fb8ff', '#d0efff']);

    /* ---- 宽屏两翼：左边极速和用时，右边 G 值 ---- */
    var fastest, used, dot, force;
    if (D.wide) {
      hud.add(win(-1115, 290, 310, 180) + win(805, 290, 310, 180) + word(-1095, 355, '极速') + word(-1095, 430, '用时') + word(825, 355, 'G 值') + '<path d="M1025 305h5v150h-5zM950 377h155v5h-155z" fill="#4a55a0"/><path d="M990 340h75v5h-75zM990 415h75v5h-75zM985 345h5v70h-5zM1065 345h5v70h-5z" fill="#6f7cd0"/>');
      fastest = value(SMALL, -825, 325, 2, 180); used = value(SMALL, -825, 400, 2, 180); force = value(SMALL, 925, 400, 2, 100);
      dot = pane(1015, 365, 30, 30); dot.add('<path d="M1020 365h15v5h5v15h-5v5h-15v-5h-5v-15h5z" fill="#ff7a93"/><path d="M1020 370h5v5h-5z" fill="#fff"/>');
    }
    /* 熄火了小狗打瞌睡 */
    var naps = [0, 1, 2].map(function (i) { var z = pane(0, 0, 40, 45); z.add('<path d="' + write(SMALL, 'z', 5, 0, 0) + '" fill="' + INK + '" stroke="' + INK + '" stroke-width="10"/><path d="' + write(SMALL, 'z', 5, 0, 0) + '" fill="#fff"/>'); return z.box; });

    var idle = E.idle || E.red * 0.08, off = 0, dusk = -1, phase = 0, wind = 0, hold = 0, n = 0, air0 = 0, thud = 0;
    /** 路面多高（格）：x 是离小土包正中几格 */
    function mound(x) { return Math.abs(x) < 23 ? 8 * Math.pow(Math.cos(x / 23 * Math.PI / 2), 1.6) : 0; }
    return function (v) {
      var r = dLim((v.rpm - idle) / (E.red - idle), 0, 1), run = v.on && v.rpm > 1, dt = dLim(v.dt || 0.016, 0, 0.1), t = v.t, i, p, x, y, k;
      n++;

      /* 景往左滚，近的快远的慢 */
      off += 165 * (1 - Math.exp(-v.kmh / 40)) * dt;          // 树和房子对比大，跑太快就成了闪
      roll(land, off); roll(mid, off * 0.3); roll(far, off * 0.08);
      if (n % 2 || n < 4) roll(cloud, off * 0.03 + t * 7);
      /* 转速高了天就晚了 */
      k = run ? dLim((r - 0.48) / 0.4, 0, 1) : 0; k = k * k * (3 - 2 * k);
      p = dusk < 0 ? k : Math.abs(dusk - k) < 0.004 ? k : near(dusk, k, dt * 0.7);
      if (p !== dusk) {
        var isDark = p > 0.005;
        dusk = p;
        for (i = 0; i < dark.length; i++) dark[i].fade(dusk).css('display', isDark ? 'block' : 'none');
        y = snap(dusk * 235); sun.go(0, 0, y).fade(1 - dusk * 1.6); low.go(0, 0, y).fade(dusk * 1.6 - 0.4); beam.fade(dusk);
      }

      /* 小车：过小土包，慢的时候压过去，快的时候飞起来 */
      var here = (((CX + V + off) / U) % 560 + 560) % 560, u = here - 300, leap = dLim(16 + v.kmh * 0.6, 0, 170), high = dLim((v.kmh - 25) * 0.13, 0, 13), up, deg, fly = 0;
      up = (mound(u - 17) + mound(u + 17)) / 2; deg = (mound(u - 17) - mound(u + 17)) * 1.1;
      if (u > 0 && u < leap && high > 1) { p = u / leap; k = 8 * (1 - p) + 4 * high * p * (1 - p); if (k > up) { up = k; fly = 1; deg = (p - 0.42) * dLim(high, 0, 14); } }
      if (air0 && !fly) thud = 1;
      air0 = fly; thud = Math.max(0, thud - dt * 6);
      car.go(deg, 0, -snap(up * U));
      shade.fade(1 - up / 40);
      k = run ? (Math.sin(off * 0.03) + Math.sin(off * 0.071) > 1.1 || (v.kmh < 3 && Math.sin(t * 9) > 0.6) ? -U : 0) : 0;
      stop.fade(v.brake ? 1 : 0);
      hull.go(dLim(-v.g * 1.4, -2, 2) + (v.brake ? 1.2 : 0), v.shift ? -U : 0, fly ? -U : thud > 0.4 ? U : v.launch ? (Math.sin(t * 14) > 0 ? U : 0) : k);
      wheel.at(v.kmh > 60 || v.launch ? 4 : Math.floor(off * 0.1) % 4);
      dog.at(v.kmh < 8 ? (t % 2.6 < 0.16 ? 1 : 0) : 1 + Math.floor(t * 5) % 2);
      wind += dt * (run ? 2.5 + Math.min(2.5, v.kmh * 0.03) : 0); scarf.at(Math.floor(wind * 2) % 4);
      hold = v.cut ? 0.5 : hold - dt; oh.fade(hold > 0 ? 1 : 0).go(0, 0, v.cut && Math.sin(t * 12) > 0 ? -U : 0);

      /* 尾气、火苗、扬尘 */
      phase += dt * (0.5 + r * 0.25);
      for (i = n % 2; i < 4; i += 2) { p = (phase + i / 4) % 1; puffs[i].box.go(0, snap(-205 - p * (40 + v.kmh * 0.9)), snap(-65 - p * 60)).fade(run ? 0.95 : 0); puffs[i].at(Math.floor(p * 5)); }
      flame.box.fade(v.flash > 0.25 ? 1 : 0); if (v.flash > 0.25) flame.at(v.pop > 0.6 ? 2 : v.pop > 0.2 ? 1 : 3);
      k = thud > 0 || v.launch || !fly && v.g > 0.3 && v.kmh > 2;
      i = n % 3; p = (phase * 1.3 + t * 1.4 + i / 3) % 1; dust[i].box.go(0, snap(-150 - p * (50 + v.kmh * 0.8)), snap(-60 - p * 24)).fade(k ? 0.95 : 0); dust[i].at(Math.floor(p * 5));

      /* 螺母：碰到车头就没了，闪一下 */
      for (i = 0; i < nuts.length; i++) {
        p = nuts[i]; x = ((p.x - here - NOSE / U + 560 * 2) % 560) * U; if (x > 1600) x -= 2800;
        if (x < 1250 && x > -520) { p.f.box.go(0, Math.round(x), p.y); if (n % 4 === i) p.f.at(Math.floor(t * 9) % 4); } else p.f.box.go(0, 1300, 0);
        k = x > 0 ? -1 : Math.floor((-x / U - 9) / 20);
        if (k !== was[i]) { if (k >= 0 && k < 5 && v.kmh > 1 && n > 2) { glint = 0; spark.box.go(0, CX + NOSE - 45, 380 + p.y + (24 - Math.round(16 * Math.sin(Math.PI * (k + 0.5) / 5)) - 9) * U); } was[i] = k; }
      }
      for (i = 0; i < 3; i++) { p = (t * 0.4 + i / 3) % 1; if (run) naps[i].fade(0); else naps[i].go(0, CX + 20 + snap(p * 70), snap(590 - p * 90)).fade(Math.sin(p * Math.PI) * 1.5); }
      glint += dt * 12; spark.box.fade(glint < 4 ? 1 : 0); if (glint < 4) spark.at(Math.floor(glint));
      k = dLim((v.kmh - 120) / 110, 0, 1) * 0.55;
      for (i = 0; i < 4; i++) { rush[i].fade(k); if (k) rush[i].go(0, snap(1300 - ((t * (1500 + i * 260) + i * 830) % 2900)), 0); }
      if (n % 4 === 0 || n < 4) for (i = 0; i < 3; i++) { p = birds[i]; p[0].box.go(0, snap(((p[1] - t * 26 - off * 0.05 + 1500) % 3000 + 3000) % 3000 - 1500), p[2] + snap(Math.sin(t * 0.8 + i * 2) * 14)); p[0].at([0, 1, 2, 1][Math.floor(t * 7 + i * 2) % 4]); }

      /* 能量条：亮到第几格，小箭头指着准确的位置 */
      k = Math.round(dLim(v.rpm / R.most, 0, 1) * N) * pitch; gate.go(0, k - BW, 0); back.go(0, BW - k, 0);
      arrow.box.go(0, snap(BX + dLim(v.rpm / R.most, 0, 1) * BW - 2), 0);
      alarm.box.fade(v.lim * 0.7);
      k = Math.min(N - 1, Math.floor(dLim(v.peak / R.most, 0, 1) * N)); if (k !== topAt) { topAt = k; top.a('d', v.peak > 1 ? 'M' + (BX + k * pitch) + ' ' + (BY - tall(k) - 10) + 'h' + (pitch - U) + 'v5h-' + (pitch - U) + 'z' : ''); }

      /* 数字 */
      rpm(String(v.num));
      kmh(String(v.spd));
      k = dGear(v); if (k !== gearWas) { pop = gearWas ? 1 : 0; gearWas = k; gear(k); }
      pop = Math.max(0, pop - dt * 5); gs.box.go(0, 0, -snap(pop * 20));
      if (n % 2 || n < 4) { gas(v.gas); air((blow ? v.boost : v.load) / 100); }
      else { peak(String(Math.round(v.peak))); gone((v.dist / 1000).toFixed(2) + ' km'); best(v.best ? v.best.toFixed(1) + ' s' : '-.-'); }
      if (D.wide) {
        if (n % 2 || n < 4) { fastest(String(Math.round(v.top || 0))); k = Math.floor(v.run || 0); used(Math.floor(k / 60) + ':' + ('0' + k % 60).slice(-2)); }
        else { dot.box.go(0, snap(dLim(v.lat, -1.5, 1.5) * 50), snap(dLim(v.g, -1.5, 1.5) * 45)); force(Math.sqrt(v.g * v.g + v.lat * v.lat).toFixed(1)); }
      }
    };
  }
};
