'use strict';
/*
 * 原车车外喇叭的播放时长上限：连续响多久、10 分钟内累计响多久。车机和手机各放一份，自检会比一个字都不差。
 * 能选哪几档由车机端的 TalkHost.java 定，在 S.guard 里，单位都是秒，头一档是默认的，0 = 不限；怎么算见 Fuse.java。
 * 换成别的档要先看一遍风险、再点一次，换回默认的直接生效。存的接口两边不一样，由各自的 ui.js 给：
 *   guardSave(b)   存，返回车机的答复，存好了重画
 */
var GUARD = {out_most: ['most', '连续响'], out_sum: ['sum', '10 分钟内累计响']}, guardWant = null;

/** 多少秒写成人看的。0 = 不限 */
function lasts(sec) { return !sec ? '不限' : sec < 60 ? sec + ' 秒' : sec / 60 + ' 分钟'; }
function guardSay(most, sum) { return '连续响 ' + lasts(most) + '，' + (sum ? '10 分钟内累计 ' + lasts(sum) : '累计不限'); }
/** 现在的上限，一句话 */
function guardNow() { return guardSay(S.guard.most, S.guard.sum); }
/** 换到车外放歌之前说一声：照现在的上限，一首歌放不放得完。where 是在哪一页改。接了 USB 声卡的放歌不归这两项管 */
function guardSong(where) {
  var g = S.guard, n = g && Math.min(g.most, g.sum || g.most);
  return !g || g.usb || n >= 300 ? '' : '现在响满 ' + lasts(n) + '会停，放整首歌要先在' + where + '调高时长上限。';
}

function guardSheet() {
  if (!S || !S.guard) return closeSheet();          // 手机刚好断线
  sheet('播放时长上限', function () {
    var g = S.guard;
    function pick(key) {
      var x = GUARD[key], list = g[x[0] + 's'];
      return '<div class="sub"><span>' + x[1] + '（默认 ' + lasts(list[0]) + '）</span></div><div class="pick' + (list.length > 4 ? ' three' : '') + '">' + list.map(function (n) {
        return '<button class="' + (n === g[x[0]] ? 'cur' : '') + '" data-do="guardSet:' + key + ':' + n + '">' + lasts(n) + '</button>';
      }).join('') + '</div>';
    }
    return '<p class="para">喊话、场景音、放歌等都算，响满自动停止。</p>' + pick('out_most') + pick('out_sum')
      + '<p class="para">' + (g.sum && g.most > g.sum ? '累计的上限更短，连续响到 ' + lasts(g.sum) + '就会停。' : '在车外放整首歌，两项都要调到 5 分钟以上。') + '</p>';
  });
  sheetKind = 'guard';
}
/** 换成不是默认的那几档，先说清楚风险 */
function guardAsk(key, n) {
  var g = S.guard;
  guardWant = {key: key, n: n};
  sheet('「' + GUARD[key][1] + '」改为' + (n ? ' ' : '') + lasts(n) + '？', function () {
    return '<p class="para big">' + svg('warn') + '响得太久，车外喇叭会过热，可能烧坏。</p><p class="para">烧坏后只能更换喇叭。建议用默认值：' + guardSay(g.mosts[0], g.sums[0]) + '。</p>'
      + '<div class="foot">' + btn('guard', '取消') + btn('guardGo', '仍要修改', 'go') + '</div>';
  });
  sheetKind = 'guard';
}
var GuardDo = {
  guard: guardSheet,
  guardSet: function (v) {
    var i = v.indexOf(':'), key = v.slice(0, i), n = +v.slice(i + 1), x = GUARD[key], b = {};
    if (n === S.guard[x[0]]) return;
    if (n !== S.guard[x[0] + 's'][0]) return guardAsk(key, n);
    b[key] = n;
    guardSave(b).then(function (d) { if (d.ok) toast('已恢复默认'); });
  },
  guardGo: function () {
    var b = {sure: true};
    b[guardWant.key] = guardWant.n;
    guardSave(b).then(function (d) { guardSheet(); if (d.ok) toast('已修改'); });
  }
};
