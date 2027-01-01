'use strict';
/*
 * 行车语的音色：普通话女声、男声，还有各地的口音。一个音色一个包，手上没有的点一下就下载。车机和手机各放一份，自检会比一个字都不差。
 * 包放在哪、怎么换，由车机端的 Voices.java 管，这里只是看和点。不一样的由各自的 ui.js 给：
 *   voiceHas()   {list, now}：有哪些，正在用哪个。没读到是 null；now 是空的 = 没连着车机，不知道在用哪个
 *   voiceNet()   正在下什么：{id, wait, done, size, why, bad, want}，见 VoiceShop.java
 *   voiceGo(b)   {op: use 换成 id，没有的先下 / get 只下载，all 是全部 / cancel 不下了, id}
 *   voicePull()  再读一次，读到了自己重画
 *   voiceElse()  没下成时多说的、多给的按钮；手机上还有正在传给车机的
 */

/** 安装包里自带的两个，不在清单里 */
var PLAIN = [{id: 'f', name: '普通话 女声', place: '普通话', who: '女声', have: true}, {id: 'm', name: '普通话 男声', place: '普通话', who: '男声', have: true}];
/** 分组显示：热门拟人、趣味角色单独排前面，其余按各地口音排 */
var HOT_VOICE = /^(meili-f|huopo-f|sajiao-f|vv-f|yj-f|bazong|boke-m|jay-m)$/;
var FUN_VOICE = /^(haimian|haixing|lanmian|mengmei|peiqi|xiaoxin|houge|xionger|luban|mengwa|silang|yizhi|tvb|popo)$/;
/** 缺的不多就一个一个下，多了下一整套 */
var FEW = 8;
/** 网上的下载地址，和 VoiceShop.java 的 PAGE 是同一个。显示时只在斜杠后面换行 */
function voiceWeb() { return AUTHOR.repo + '/releases/tag/voices'; }
function voiceUrl() { return voiceWeb().replace(/\//g, '/<wbr>'); }

function voiceAll() { return PLAIN.concat(voiceHas().list); }
function voiceOf(id) { return voiceHas() && voiceAll().filter(function (x) { return x.id === id; })[0]; }
/** 正在用的叫什么 */
function voiceName() { var v = voiceHas(), x = v && voiceOf(v.now); return x ? x.name : ''; }
function voiceMiss() { return voiceHas().list.filter(function (x) { return !x.have; }); }

function voiceSheet() {
  sheet('音色', voiceView, 0, 'wide');
  sheetKind = 'voice';
  voicePull();
}
function voiceView() {
  var v = voiceHas(), n = voiceNet(), x, miss, hot = [], fun = [], places = [], t, d, keys = '';
  if (!v) return '<p class="para">正在读取</p>';
  v.list.forEach(function (o) {
    if (HOT_VOICE.test(o.id)) return hot.push(o);
    if (FUN_VOICE.test(o.id)) return fun.push(o);
    var p = o.place || o.name, g = places.filter(function (y) { return y[0] === p; })[0];
    if (g) g[1].push(o); else places.push([p, [o]]);
  });
  x = voiceOf(n.id);
  miss = voiceMiss();
  if (n.id) {
    t = '正在下载' + (x ? '：' + x.name : '全部音色') + (n.size ? '，' + Math.floor(n.done / n.size * 100) + '%' : '');
    d = (n.wait.length ? '还有 ' + n.wait.length + ' 个在排队。' : '') + (x && n.want === n.id ? '下好自动换上' : '');
    keys = btn('voiceStop', '取消下载');
  } else if (n.why) {
    t = '下载失败';
    d = n.why;
    keys = btn('voiceGet:' + n.bad, '重试');
  } else {
    t = v.now ? '正在用：' + voiceName() : '点一个下载';
    d = v.now ? '点一下换上，车里会放一句。' + (miss.length ? '虚线框的要先下载' : '') : '下好先存在手机上，连上车机自动传过去';
    if (miss.length) keys = btn('voiceMost', '下载全部，' + mb(miss.reduce(function (a, o) { return a + o.size; }, 0)), '', 'down');
  }
  function chip(o, full) {
    var run = n.id === o.id && n.size, soon = n.id === o.id || n.wait.indexOf(o.id) >= 0 || n.id === 'all' && !o.have;
    return '<button class="' + (o.id === v.now ? 'cur' : o.have ? '' : soon ? 'far soon' : 'far') + '" data-do="voiceUse:' + esc(o.id) + '">' + (run ? '<i style="width:' + (n.done / n.size * 100).toFixed(0) + '%"></i>' : '') + '<span class="cut">' + esc(full ? o.name : o.who || '使用') + '</span></button>';
  }
  function cards(title, list) {
    return list.length ? '<div class="vsec">' + title + '</div><div class="vcards">' + list.map(function (o) { return chip(o, true); }).join('') + '</div>' : '';
  }
  return '<div class="vtop"><div><div class="t">' + esc(t) + '</div><div class="d">' + esc(d) + '</div></div>' + keys + btn('packs', '导入、导出') + '</div>' + voiceElse()
    + '<div class="vox plain"><b class="b cut">普通话</b>' + PLAIN.map(function (o) { return chip(o, false); }).join('') + '</div>'
    + cards('热门拟人', hot)
    + cards('趣味角色', fun)
    + (places.length ? '<div class="vsec">各地口音</div><div class="voxes">' + places.map(function (g) { return '<div class="vox"><b class="b cut">' + esc(g[0]) + '</b>' + g[1].map(function (o) { return chip(o, false); }).join('') + '</div>'; }).join('') + '</div>' : '')
    + '<p class="para">角色和口音是用 AI 合成的，和当地人说的会有出入。</p>';
}
/* 下着的时候要看进度。加 window 是因为它在 ui.js 里，页面打开得慢时那边还没加载 */
setInterval(function () { if (!document.hidden && window.sheetKind === 'voice' && voiceNet().id) voicePull(); }, 700);

/** 这一页的按钮，各自并进 ui.js 的 Do 里 */
var VoiceDo = {
  voices: voiceSheet,
  voiceUse: function (id) { voiceGo({op: 'use', id: id}); },
  voiceGet: function (id) { voiceGo({op: 'get', id: id}); },
  voiceMost: function () { var a = voiceMiss(); (a.length > FEW ? [{id: 'all'}] : a).forEach(function (o) { voiceGo({op: 'get', id: o.id}); }); },
  voiceStop: function () { voiceGo({op: 'cancel'}); }
};
