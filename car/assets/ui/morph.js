'use strict';
/*
 * 变声：松手播出的话，先请火山引擎转成文字，再用选好的音色念出来。车机和手机各放一份，自检会比一个字都不差。
 * 怎么做的见车机端的 Morph.java。账号存在车机上；手机没连车机时先存在手机上，连上自动送过去。不一样的由各自的 ui.js 给：
 *   morphHas()   {has 填过账号, voice 音色编号}。车机端太旧、没有这个功能是 null
 *   morphApi(b)  op 见 Morph.java，没有 op = 看看
 *   morphCar()   连着车机，能试听
 *   morphWay()   现在的播放方式叫什么、不会变声：[叫什么, 按钮, 按钮上的字]；会变声是 null
 *   morphNote()  填账号时多说的一句，没有是空的
 *   morphWeb()   教程里去控制台的按钮，打不开网页的是空的
 */

/** 火山引擎「语音合成 2.0」的音色，名字照它的音色列表；编号去掉头尾，怎么拼见 Volc.java。都用真账号试过。会说方言的只有几个，编号后面带上哪种 */
var MORPH = [
  ['角色', [['male_sunwukong', '猴哥'], ['male_zhubajie', '猪八戒'], ['male_tangseng', '唐僧'], ['male_xionger', '熊二'], ['female_peiqi', '佩奇猪'], ['female_yingtaowanzi', '樱桃丸子'], ['male_lanyinmianbao', '懒音绵宝'],
    ['male_lubanqihao', '鲁班七号'], ['male_zhuangzhou', '庄周'], ['male_silang', '四郎'], ['female_wuzetian', '武则天'], ['female_gujie', '顾姐'], ['female_linxiao', '林潇'], ['female_lingling', '玲玲姐姐'],
    ['female_chunribu', '春日部姐姐'], ['female_ganmaodianyin', '感冒电音姐姐'], ['female_tvbnv', 'TVB 女声'], ['male_yizhipiannan', '译制片男'], ['male_guanggaojieshuo', '广告解说'], ['male_cixingjieshuonan', '磁性解说'],
    ['male_xuanyijieshuo', '悬疑解说'], ['female_mizai', '咪仔'], ['female_popo', '婆婆'], ['male_aojiaobazong', '傲娇霸总'], ['female_zhishuaiyingzi', '直率英子'], ['female_chanmeinv', '谄媚女声'], ['female_gufengshaoyu', '古风少御'],
    ['male_qingcang', '擎苍']]],
  ['女声', [['female_vv', 'Vivi'], ['female_xiaohe', '小何'], ['female_shuangkuaisisi', '爽快思思'], ['female_cancan', '知性灿灿'], ['female_tianmeitaozi', '甜美桃子'], ['female_linjianvhai', '邻家女孩'], ['female_gaolengyujie', '高冷御姐'],
    ['female_meilinvyou', '魅力女友'], ['female_sajiaoxuemei', '撒娇学妹'], ['female_wenroushunv', '温柔淑女'], ['female_kailangjiejie', '开朗姐姐'], ['female_kefunvsheng', '暖阳女声'], ['female_liuchangnv', '流畅女声'],
    ['female_wenroumama', '温柔妈妈'], ['female_mengyatou', '萌丫头'], ['female_qiaopinv', '俏皮女声']]],
  ['男声', [['male_m191', '云舟'], ['male_taocheng', '小天'], ['male_liufei', '刘飞'], ['male_shaonianzixin', '少年梓辛'], ['male_linjiananhai', '邻家男孩'], ['male_wennuanahu', '温暖阿虎'], ['male_ruyaqingnian', '儒雅青年'],
    ['male_huolixiaoge', '活力小哥'], ['male_baqiqingshu', '霸气青叔'], ['male_fanjuanqingnian', '反卷青年'], ['male_yuanboxiaoshu', '渊博小叔'], ['male_yangguangqingnian', '阳光青年'], ['male_dongfanghaoran', '东方浩然'],
    ['male_shenyeboke', '深夜播客'], ['male_jieshuoxiaoming', '解说小明'], ['male_dayi', '大壹']]],
  ['童声', [['male_naiqimengwa', '奶气萌娃'], ['male_tiancaitongsheng', '天才童声'], ['male_liangsangmengzai', '亮嗓萌仔'], ['female_xiaoxue', '儿童绘本'], ['female_shaoergushi', '少儿故事']]],
  ['方言', [].concat.apply([], [['dongbei', '东北话'], ['sichuan', '四川话'], ['shaanxi', '陕西话'], ['henan', '河南话'], ['yue', '粤语'], ['shanghai', '上海话'], ['beijing', '北京话'], ['tianjin', '天津话']].map(function (x) {
    return [['female_xiaohe:' + x[0], x[1] + ' 女'], ['male_m191:' + x[0], x[1] + ' 男']];
  }))]
];
/** 开通、看账号都在这里 */
var MORPH_SITE = 'https://console.volcengine.com/speech/new';
/** 存着的那份：{has, appid, tail Token 尾号, say 上次连得怎样, fine 连上了, heard 上一句听成了什么} */
var MP = null;
/** 这一页上：{tip 教程展开了, open 正在改账号, appid, token 填到哪了, busy 正在做什么, told 刚才的结果, sure 点过一次删除, no 第几次, key 照什么情况读的} */
var MX = null;

/** 正在用的音色叫什么，不变声是空的 */
function morphName() {
  var m = morphHas(), name = '';
  if (!m || !m.has) return '';
  MORPH.forEach(function (g) { g[1].forEach(function (x) { if (x[0] === m.voice) name = x[1]; }); });
  return name || m.voice;
}
/** 设置里那一行右边的字 */
function morphState() { var m = morphHas(); return !m ? '车机端要更新' : !m.has ? '未设置' : morphName() || '不变声'; }

function morphSheet() {
  MX = {tip: false, open: false, appid: '', token: '', busy: '', told: '', sure: false, no: 0, key: ''};
  MP = null;
  sheet('变声', function () { setTimeout(morphFill, 0); return morphView(); }, 0, 'wide');
  sheetKind = 'morph';
}
function morphPull(b) {
  return morphApi(b || {}).then(function (d) {
    if (d.ok) MP = d;
    return d;
  });
}
function morphDraw() { if (sheetKind === 'morph') sheetPaint(); }

function morphView() {
  var h = morphHas(), key;
  if (!h) return '<p class="para">车机端版本太低，更新后才能变声。</p>';
  key = morphCar() + ',' + h.has;
  if (MX.key !== key) {            // 刚打开；开着的时候连上了车机，或者那边填好、删了
    MX.key = key;
    setTimeout(function () { morphPull().then(morphDraw); }, 0);
  }
  if (!MP) return '<p class="para">正在读取</p>';
  return !MP.has || MX.open ? morphForm() : morphPick(h);
}

/** 教程，点开才看得到 */
function morphTip() {
  function p(list) { return list.map(function (x) { return '<p>' + x + '</p>'; }).join(''); }
  return '<div class="qa' + (MX.tip ? ' current' : '') + '"><button data-do="morphTip" aria-expanded="' + MX.tip + '"><span>怎么开通、怎么用</span><b>' + (MX.tip ? '−' : '+') + '</b></button>'
    + (MX.tip ? '<div class="answer">' + p([
      '1. 用手机或电脑的浏览器打开 ' + MORPH_SITE.replace('https://', '').replace(/\//g, '/<wbr>') + '，注册火山引擎并完成实名认证。',
      '2. 在「开通管理」里开通「豆包流式语音识别模型 2.0」和「豆包语音合成模型 2.0」，都有免费试用。',
      '3. 在「API Key 管理」里复制 API Key，粘贴到 Access Token 一栏，APP ID 不填。用旧版控制台的，在「API 服务中心」里复制 APP ID 和 Access Token，两项都填。手机端和车机端填一边就行。',
      '4. 保存后选一个音色，车里会放一句。',
      '5. 播放方式选「松手播出」，用手机喊话选「说完再播」。按住说话，松手后等一两秒播到车外。实时喊话和录音试听不变声。',
      '费用由火山引擎收取。新开通可试用半年：识别 20 小时，合成 2 万字。之后识别每小时 1 元，合成每万字 3 元，说 100 句不到 1 元。以控制台显示为准。',
      '车机要能上网。念的是转成的文字：语气、笑声、唱歌不会保留，听错的字也会照着念。没成功时播原声，并提示原因。说的话会发给火山引擎，请勿冒充他人。'
    ]) + morphWeb() + '</div>' : '') + '</div>';
}

/** 填账号。框里的字不写进来，由 morphFill 放：不然一重画，正在打的会丢 */
function morphForm() {
  var run = MX.busy === 'save', note = morphNote();
  function field(id, name, hint) { return '<label>' + name + '<input class="field" id="x_' + id + '" placeholder="' + esc(hint) + '" autocomplete="off" autocapitalize="off" spellcheck="false"></label>'; }
  return (MP.has ? '' : '<p class="para">松手后，先请火山引擎把这句话转成文字，再用选好的音色念出来，播到车外。需要填写自己的账号。</p>') + morphTip()
    + '<div class="form">' + field('appid', 'APP ID', '用 API Key 的不填') + field('token', 'Access Token', MP.has ? '已保存' + (MP.tail ? '，尾号 ' + MP.tail : '') + '，不改就留空' : '粘贴 Access Token 或 API Key') + '</div>'
    + (run || MX.told ? '<p class="para told">' + (run ? '<i class="spin"></i>正在连接火山引擎' : esc(MX.told)) + '</p>' : note ? '<p class="para">' + note + '</p>' : '')
    + '<div class="foot">' + (MP.has ? btn('morphBack', '取消') : '') + btn('morphSave', morphCar() ? '保存并测试' : '保存', 'hi') + '</div>';
}
/** 新画出来的框，把填过的放回去 */
function morphFill() {
  if (sheetKind !== 'morph') return;
  ['appid', 'token'].forEach(function (k) { var el = $('#x_' + k); if (el && !el._mine) { el._mine = true; el.value = MX[k]; } });
}
function morphKeep() { ['appid', 'token'].forEach(function (k) { var el = $('#x_' + k); if (el) MX[k] = el.value.trim(); }); }
document.addEventListener('input', function (e) { if (/^x_/.test(e.target.id)) morphKeep(); });

/** 填好了：选音色、试听 */
function morphPick(h) {
  var name = morphName(), car = morphCar(), run = MX.busy === 'hear', ring = S && S.cabin === 'morph', way = name && morphWay(), note = morphNote();
  return '<div class="vtop"><div><div class="t">' + (name ? '正在用：' + esc(name) : '现在不变声') + '</div><div class="d">'
    + (run ? '<i class="spin"></i>正在变声' : !car ? note : name ? esc(MX.told) || '松手播出时变声，要多等一两秒' : esc(MX.told && MX.told + '。') + '点一个音色，车里会放一句') + '</div></div>'
    + (name && car ? btn('morphHear', run ? '取消' : ring ? '停止' : '车里试听', '', run || ring ? 'stop' : 'play') : '') + (name ? btn('morphVoice:', '关闭变声') : '') + '</div>'
    + (way ? mindItem('现在不会变声', '播放方式是「' + way[0] + '」', btn(way[1], way[2], 'hi ' + MIND_SMALL)) : '')
    + (name && MP.heard ? '<p class="para">上一句听成：' + esc(MP.heard.length > 60 ? MP.heard.slice(0, 60) + '…' : MP.heard) + '</p>' : '')
    + MORPH.map(function (g) {
      return '<div class="vsec">' + g[0] + '</div><div class="vcards">' + g[1].map(function (x) { return '<button class="' + (x[0] === h.voice ? 'cur' : '') + '" data-do="morphVoice:' + x[0] + '"><span class="cut">' + x[1] + '</span></button>'; }).join('') + '</div>';
    }).join('')
    + '<div class="vsec">账号</div>'
    + mindItem(MP.appid ? 'APP ID ' + esc(MP.appid) : '火山引擎 API Key', (MP.appid ? 'Access Token ' : '') + (MP.tail ? '尾号 ' + esc(MP.tail) : '已保存'), btn('morphEdit', '修改', MIND_SMALL) + btn('morphOff', MX.sure ? '确定删除' : '删除', MIND_SMALL))
    + morphTip();
}

/** 在车里放一句。go = 刚换了音色，正在放的不要了 */
function morphPlay(go) {
  var no = ++MX.no;
  MX.busy = 'hear';
  MX.told = '';
  morphDraw();
  morphPull({op: 'hear', go: go}).then(function (d) {
    if (no !== MX.no) return;
    MX.busy = '';
    MX.told = d.ok ? d.say : d.error;
    morphDraw();
  });
}

/** 这一页的按钮，各自并进 ui.js 的 Do 里 */
var MorphDo = {
  morph: morphSheet,
  morphTip: function () { morphKeep(); MX.tip = !MX.tip; morphDraw(); },
  morphEdit: function () { MX.open = true; MX.sure = false; MX.told = ''; MX.appid = MP.appid; MX.token = ''; morphDraw(); },
  morphBack: function () { MX.open = false; MX.told = ''; morphDraw(); },
  morphSave: function () {
    if (MX.busy) return;
    morphKeep();
    if (document.activeElement) document.activeElement.blur();
    MX.busy = 'save';
    MX.told = '';
    morphDraw();
    morphPull({op: 'save', appid: MX.appid, token: MX.token}).then(function (d) {
      MX.busy = '';
      MX.told = d.say || '';
      MX.open = d.ok ? d.fine === false : MX.open;         // 连不上的留在这里改
      if (d.ok && !MX.open) MX.token = '';
      morphDraw();
    });
  },
  morphVoice: function (v) {
    MX.sure = false;
    MX.told = '';
    MX.no++;
    MX.busy = '';
    morphPull({op: 'voice', voice: v}).then(function (d) { morphDraw(); if (d.ok && v && morphCar()) morphPlay(true); });
  },
  morphHear: function () {
    if (MX.busy !== 'hear' && S.cabin !== 'morph') return morphPlay(false);
    MX.no++;
    MX.busy = '';
    morphPull({op: 'hear'}).then(morphDraw);
  },
  morphOff: function () {
    if (!MX.sure) { MX.sure = true; return morphDraw(); }
    MX.sure = false;
    MX.appid = MX.token = MX.told = '';
    morphPull({op: 'off'}).then(function (d) { morphDraw(); if (d.ok) toast('账号已删除'); });
  }
};
