package com.qitong.gateway

/** 后台 JS 第一部分：核心框架 + 首页 + 服务商 */
object AdminJs1 {
  fun js(): String = """
var token = localStorage.getItem('qt_token') || '';
if(!token){ location.href='/login'; }
var state = { providers: [], models: [], keys: [], rules: [], conversations: [], currentChatConv: 0 };
function $(id){ return document.getElementById(id); }
function esc(s){ if(s==null) return ''; return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/'/g,'&#39;').replace(/\"/g,'&quot;'); }
// ★ v1.218 修复「页面加载中…加载不完」：JS 误用 Kotlin 的 .take(N)——String 无此方法，渲染列表抛 TypeError 卡死；补 polyfill 全局生效（subagent/MP关键词/知识库 3 处）
String.prototype.take = function(n){ return this.length > n ? this.slice(0, n) : this; };
function toast(msg, ok){ var t=$('toast'); t.textContent=msg; t.className='toast show '+(ok?'ok':'err'); setTimeout(function(){ t.className='toast'; }, 2600); }
function fmtBytes(b){ b=b||0; if(b<1024)return b+'B'; if(b<1048576)return(b/1024).toFixed(1)+'KB'; if(b<1073741824)return(b/1048576).toFixed(1)+'MB'; return(b/1073741824).toFixed(2)+'GB'; }
function fmtNum(n){ n=n||0; return n.toLocaleString?n.toLocaleString():String(n); }
function fmtUptime(s){ s=s||0; if(s<60)return s+'秒'; if(s<3600)return Math.floor(s/60)+'分钟'; if(s<86400)return Math.floor(s/3600)+'小时'; return Math.floor(s/86400)+'天'; }
// ===== i18n 多语言引擎（15语言全界面翻译） =====
var I18N = {
 zh: { home:'首页', providers:'服务商', models:'模型', speedtest:'测速排行', chat:'内置聊天', keys:'API密钥', rules:'路由规则', usage:'用量统计', tickets:'工单中心', profile:'个人中心', settings:'网关设置', logs:'操作日志', announcements:'公告管理', users:'用户管理', about:'关于我们', search:'搜索', online:'在线', offline:'离线', save:'保存', cancel:'取消', delete:'删除', edit:'编辑', add:'添加', confirm:'确定', loading:'加载中...', none:'暂无数据' },
 'zh-tw': { home:'首頁', providers:'服務商', models:'模型', speedtest:'測速排行', chat:'內置聊天', keys:'API密鑰', rules:'路由規則', usage:'用量統計', tickets:'工單中心', profile:'個人中心', settings:'網關設置', logs:'操作日誌', announcements:'公告管理', users:'用戶管理', about:'關於我們', search:'搜索', online:'在線', offline:'離線', save:'保存', cancel:'取消', delete:'刪除', edit:'編輯', add:'添加', confirm:'確定', loading:'加載中...', none:'暫無數據' },
 en: { home:'Home', providers:'Providers', models:'Models', speedtest:'Speed Test', chat:'Chat', keys:'API Keys', rules:'Routing', usage:'Usage', tickets:'Tickets', profile:'Profile', settings:'Settings', logs:'Logs', announcements:'Announcements', users:'Users', about:'About', search:'Search', online:'Online', offline:'Offline', save:'Save', cancel:'Cancel', delete:'Delete', edit:'Edit', add:'Add', confirm:'OK', loading:'Loading...', none:'No data' },
 ja: { home:'ホーム', providers:'プロバイダー', models:'モデル', speedtest:'速度テスト', chat:'チャット', keys:'APIキー', rules:'ルーティング', usage:'使用量', tickets:'チケット', profile:'プロフィール', settings:'設定', logs:'ログ', announcements:'お知らせ', users:'ユーザー', about:'情報', search:'検索', online:'オンライン', offline:'オフライン', save:'保存', cancel:'キャンセル', delete:'削除', edit:'編集', add:'追加', confirm:'OK', loading:'読み込み中...', none:'データなし' },
 ko: { home:'홈', providers:'제공자', models:'모델', speedtest:'속도 테스트', chat:'채팅', keys:'API 키', rules:'라우팅', usage:'사용량', tickets:'티켓', profile:'프로필', settings:'설정', logs:'로그', announcements:'공지', users:'사용자', about:'정보', search:'검색', online:'온라인', offline:'오프라인', save:'저장', cancel:'취소', delete:'삭제', edit:'편집', add:'추가', confirm:'확인', loading:'로딩 중...', none:'데이터 없음' },
 es: { home:'Inicio', providers:'Proveedores', models:'Modelos', speedtest:'Test Velocidad', chat:'Chat', keys:'Claves API', rules:'Rutas', usage:'Uso', tickets:'Tickets', profile:'Perfil', settings:'Ajustes', logs:'Registros', announcements:'Anuncios', users:'Usuarios', about:'Acerca', search:'Buscar', online:'En línea', offline:'Fuera', save:'Guardar', cancel:'Cancelar', delete:'Eliminar', edit:'Editar', add:'Añadir', confirm:'OK', loading:'Cargando...', none:'Sin datos' },
 fr: { home:'Accueil', providers:'Fournisseurs', models:'Modèles', speedtest:'Test Vitesse', chat:'Chat', keys:'Clés API', rules:'Routage', usage:'Usage', tickets:'Tickets', profile:'Profil', settings:'Paramètres', logs:'Journaux', announcements:'Annonces', users:'Utilisateurs', about:'À propos', search:'Rechercher', online:'En ligne', offline:'Hors ligne', save:'Enregistrer', cancel:'Annuler', delete:'Supprimer', edit:'Modifier', add:'Ajouter', confirm:'OK', loading:'Chargement...', none:'Aucune donnée' },
 de: { home:'Start', providers:'Anbieter', models:'Modelle', speedtest:'Geschwindigkeit', chat:'Chat', keys:'API-Schlüssel', rules:'Routing', usage:'Nutzung', tickets:'Tickets', profile:'Profil', settings:'Einstellungen', logs:'Protokolle', announcements:'Ankündigungen', users:'Benutzer', about:'Über', search:'Suchen', online:'Online', offline:'Offline', save:'Speichern', cancel:'Abbrechen', delete:'Löschen', edit:'Bearbeiten', add:'Hinzufügen', confirm:'OK', loading:'Laden...', none:'Keine Daten' },
 ru: { home:'Главная', providers:'Провайдеры', models:'Модели', speedtest:'Тест скорости', chat:'Чат', keys:'API-ключи', rules:'Маршруты', usage:'Использование', tickets:'Тикеты', profile:'Профиль', settings:'Настройки', logs:'Журналы', announcements:'Объявления', users:'Пользователи', about:'О нас', search:'Поиск', online:'В сети', offline:'Офлайн', save:'Сохранить', cancel:'Отмена', delete:'Удалить', edit:'Изменить', add:'Добавить', confirm:'ОК', loading:'Загрузка...', none:'Нет данных' },
 pt: { home:'Início', providers:'Provedores', models:'Modelos', speedtest:'Teste Velocidade', chat:'Chat', keys:'Chaves API', rules:'Rotas', usage:'Uso', tickets:'Tickets', profile:'Perfil', settings:'Configurações', logs:'Registros', announcements:'Anúncios', users:'Usuários', about:'Sobre', search:'Buscar', online:'Online', offline:'Offline', save:'Salvar', cancel:'Cancelar', delete:'Excluir', edit:'Editar', add:'Adicionar', confirm:'OK', loading:'Carregando...', none:'Sem dados' },
 vi: { home:'Trang chủ', providers:'Nhà cung cấp', models:'Mô hình', speedtest:'Kiểm tra tốc độ', chat:'Trò chuyện', keys:'Khóa API', rules:'Định tuyến', usage:'Sử dụng', tickets:'Ticket', profile:'Hồ sơ', settings:'Cài đặt', logs:'Nhật ký', announcements:'Thông báo', users:'Người dùng', about:'Giới thiệu', search:'Tìm kiếm', online:'Trực tuyến', offline:'Ngoại tuyến', save:'Lưu', cancel:'Hủy', delete:'Xóa', edit:'Sửa', add:'Thêm', confirm:'OK', loading:'Đang tải...', none:'Không có dữ liệu' },
 th: { home:'หน้าแรก', providers:'ผู้ให้บริการ', models:'โมเดล', speedtest:'ทดสอบความเร็ว', chat:'แชท', keys:'คีย์ API', rules:'เส้นทาง', usage:'การใช้งาน', tickets:'ตั๋ว', profile:'โปรไฟล์', settings:'ตั้งค่า', logs:'บันทึก', announcements:'ประกาศ', users:'ผู้ใช้', about:'เกี่ยวกับ', search:'ค้นหา', online:'ออนไลน์', offline:'ออฟไลน์', save:'บันทึก', cancel:'ยกเลิก', delete:'ลบ', edit:'แก้ไข', add:'เพิ่ม', confirm:'ตกลง', loading:'กำลังโหลด...', none:'ไม่มีข้อมูล' },
 ar: { home:'الرئيسية', providers:'الموفرون', models:'النماذج', speedtest:'اختبار السرعة', chat:'الدردشة', keys:'مفاتيح API', rules:'التوجيه', usage:'الاستخدام', tickets:'التذاكر', profile:'الملف', settings:'الإعدادات', logs:'السجلات', announcements:'الإعلانات', users:'المستخدمون', about:'حول', search:'بحث', online:'متصل', offline:'غير متصل', save:'حفظ', cancel:'إلغاء', delete:'حذف', edit:'تعديل', add:'إضافة', confirm:'موافق', loading:'جار التحميل...', none:'لا توجد بيانات' },
 hi: { home:'होम', providers:'प्रदाता', models:'मॉडल', speedtest:'स्पीड टेस्ट', chat:'चैट', keys:'API कुंजी', rules:'रूटिंग', usage:'उपयोग', tickets:'टिकट', profile:'प्रोफ़ाइल', settings:'सेटिंग्स', logs:'लॉग', announcements:'घोषणाएँ', users:'उपयोगकर्ता', about:'परिचय', search:'खोज', online:'ऑनलाइन', offline:'ऑफ़लाइन', save:'सहेजें', cancel:'रद्द करें', delete:'हटाएँ', edit:'संपादित करें', add:'जोड़ें', confirm:'ठीक', loading:'लोड हो रहा...', none:'कोई डेटा नहीं' },
 id: { home:'Beranda', providers:'Penyedia', models:'Model', speedtest:'Tes Kecepatan', chat:'Chat', keys:'Kunci API', rules:'Routing', usage:'Penggunaan', tickets:'Tiket', profile:'Profil', settings:'Pengaturan', logs:'Log', announcements:'Pengumuman', users:'Pengguna', about:'Tentang', search:'Cari', online:'Daring', offline:'Luring', save:'Simpan', cancel:'Batal', delete:'Hapus', edit:'Ubah', add:'Tambah', confirm:'OK', loading:'Memuat...', none:'Tidak ada data' }
};
var curLang = localStorage.getItem('qt_lang') || 'zh';
function t(key){ var d = I18N[curLang] || I18N.zh; return d[key] !== undefined ? d[key] : (I18N.zh[key] !== undefined ? I18N.zh[key] : key); }
// 应用语言：翻译菜单/底部导航/顶栏（页面数据由 loaders 重渲染）
function applyLang(){
 var map = { dashboard:'home', providers:'providers', models:'models', speedtest:'speedtest', chat:'chat', keys:'keys', rules:'rules', usage:'usage', tickets:'tickets', profile:'profile', settings:'settings', logs:'logs', announcements:'announcements', users:'users', about:'about' };
 document.querySelectorAll('.sidebar nav a[data-page], .bottom-nav a[data-page]').forEach(function(a){
  var key = map[a.getAttribute('data-page')];
  if(key) a.querySelector('b').textContent = t(key);
 });
 $('userInfo').textContent = localStorage.getItem('qt_user') || '';
}
function saveLangLocal(lang){ curLang = lang; localStorage.setItem('qt_lang', lang); applyLang(); }
function openModal(title, html, onSave, opts){
 opts = opts || {};
 // ★ v1.166 修复“保存无保存”：未传 onSave 的纯展示弹窗自动隐藏保存按钮，不覆盖 window.modalSave
 if(typeof onSave !== 'function'){ opts.hideFooter = true; onSave = function(){}; }
 $('modalTitle').textContent = title;
 var footer = opts.hideFooter ? '' : '<div style="margin-top:14px;display:flex;gap:10px"><button class="btn" onclick="modalSave()">保存</button><button class="btn-ghost" onclick="closeModal()">取消</button></div>';
 $('modalBody').innerHTML = html + footer;
 window.modalSave = onSave;
 $('modal').classList.add('show');
}
function modalSave(){
 if(typeof window.modalSave === 'function') window.modalSave();
}
function closeModal(){ $('modal').classList.remove('show'); }
function api(url, opts){
 opts = opts || {};
 opts.method = opts.method || 'GET';
 var headers = { 'Authorization': 'Bearer ' + token };
 var body = opts.body;
 if(body && typeof body === 'object'){ headers['Content-Type'] = 'application/json'; body = JSON.stringify(body); }
 // ★ v1.218 修复「加载中一直显示」：fetch 默认无超时，网络挂起时 promise 永不 resolve → 占位加载文案永不替换
 //   加 15s 超时 AbortController，超时返回明确的网络错误标志（调用方可自行判断展示错误占位）
 return new Promise(function(resolve){
  var ctrl = null;
  if(typeof AbortController !== 'undefined') { ctrl = new AbortController(); var t = setTimeout(function(){ try{ctrl.abort();}catch(e){} }, (opts.timeout||15000)); }
  var p = ctrl ? fetch(url, { method: opts.method, headers: headers, body: body, signal: ctrl.signal }) : fetch(url, { method: opts.method, headers: headers, body: body });
  p.then(function(res){
   if(ctrl){ clearTimeout(t); }
   return res.text().then(function(txt){
    var data = null;
    try { data = JSON.parse(txt); } catch(e){ data = { code:-1, msg:'响应异常' }; }
    if(res.status === 401){ localStorage.removeItem('qt_token'); location.href='/login'; }
    resolve(data);
   });
  }).catch(function(err){
   if(ctrl){ clearTimeout(t); }
   resolve({ code:-1, msg:'网络错误: '+err.message, timeout:true });
  });
 });
}
/** ★ v1.218 带加载态控制的统一请求：setLoading 可传函数或元素ID；失败自动替换"加载中"为错误提示 */
function apiL(url, opts, loadingEl){
 var el = typeof loadingEl === 'string' ? document.getElementById(loadingEl) : loadingEl;
 var setLoading = function(txt){ if(el) el.innerHTML = txt; };
 if(setLoading && el) setLoading('<div style="color:var(--muted);padding:14px;text-align:center;font-size:12px">⏳ 加载中…</div>');
 opts = opts || {};
 return api(url, opts).then(function(r){
  if(!r || r.code !== 0){
   if(setLoading && el) setLoading('<div style="color:var(--red);padding:14px;text-align:center;font-size:12px">⚠️ ' + ((r&&r.msg)||'加载失败') + (r&&r.timeout ? '（请求超时，请检查网络/服务）' : '') + ' <button class="btn-ghost btn-sm" style="margin-left:6px" onclick="' + (opts._reload||'') + '">重试</button></div>');
   }
  return r;
 });
}
// ===== 导航 =====
var loaders = {};
function switchView(pg){
 document.querySelectorAll('.view').forEach(function(v){ v.classList.remove('active'); });
 var el = $('view-' + pg); if(el) el.classList.add('active');
 document.querySelectorAll('.sidebar nav a, .bottom-nav a').forEach(function(a){
  a.classList.toggle('active', a.getAttribute('data-page') === pg);
 });
 closeSidebar();
 var fn = loaders[pg]; if(fn) fn();
}
function toggleSidebar(){
 var s=$('sidebar'), m=$('mask');
 if(s.classList.contains('open')){ s.classList.remove('open'); m.classList.remove('show'); }
 else { s.classList.add('open'); m.classList.add('show'); }
}
function closeSidebar(){ $('sidebar').classList.remove('open'); $('mask').classList.remove('show'); }
document.addEventListener('click', function(e){
 var a = e.target.closest ? e.target.closest('a[data-page]') : null;
 if(a){ e.preventDefault(); switchView(a.getAttribute('data-page')); }
});
function doLogout(){ localStorage.removeItem('qt_token'); location.href='/login'; }
// 全局搜索：模糊匹配页面并跳转
function globalSearch(){
 var q = ($('globalSearch') ? $('globalSearch').value : '').trim().toLowerCase();
 if(!q) return;
 var map = [
  ['首页','dashboard'],['服务商','providers'],['模型','models'],['测速','speedtest'],
  ['聊天','chat'],['密钥','keys'],['路由','rules'],['用量','usage'],
  ['工单','tickets'],['个人','profile'],['设置','settings'],['日志','logs'],
  ['公告','announcements'],['用户','users'],['关于','about']
 ];
 // 加上英文/拼音匹配
 map.push(['home','dashboard'],['provider','providers'],['model','models'],['speed','speedtest'],
  ['chat','chat'],['key','keys'],['rule','rules'],['usage','usage'],
  ['ticket','tickets'],['profile','profile'],['setting','settings'],['log','logs'],
  ['announce','announcements'],['user','users'],['about','about']);
 var hit = map.filter(function(m){ return m[0].toLowerCase().indexOf(q) >= 0 || q.indexOf(m[0].toLowerCase()) >= 0; });
 if(hit.length){ switchView(hit[0][1]); if($('globalSearch')) $('globalSearch').value=''; }
 else toast('未找到页面: ' + q, false);
}
// ===== 首页（完整功能：启停/地址/自动测速/强制选择模型/三指标排行榜/池灯） =====
loaders.dashboard = function(){
 var box = $('view-dashboard');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
api('/api/status').then(function(r){
   var st = r.data;
   if(!st) return;
   // ★ v1.170 全局角色标记（显示名管理等处按角色区分提示文案）
   window._qtIsAdmin = !!st.isAdmin;
   // 用户余额（顶部）
  api('/api/me/balance').then(function(br){
   var bal = br.data || {};
   var balEl = $('view-dashboard') ? document.querySelector('#view-dashboard .bal-card') : null;
   if(balEl){
    balEl.innerHTML = '<div class="stat"><div class="num" style="color:var(--green)">¥'+(bal.balance||0).toFixed(2)+'</div><div class="lbl">我的余额</div></div>' +
     (bal.quotaLimit>0 ? '<div class="stat"><div class="num">'+fmtNum(bal.quotaUsed||0)+' / '+fmtNum(bal.quotaLimit)+'</div><div class="lbl">额度(token)</div></div>' : '') +
     '<div class="stat"><div class="num">'+(bal.totalRecharge||0).toFixed(2)+'</div><div class="lbl">累计充值</div></div>';
   }
  });
  // 模型排行榜（三指标 + 全部已启用模型 + 点灯=强制切换）
  var rankRows = '';
  // ★ v1.267 状态徽章：正常/冷却中/失败/待测速 四态可辨（原只有「正常/待测速」，测过但失败的也显示待测速，看不出能不能用）
  // ★ v1.273 状态徽章追加「实测通道图标」：首页与测速排行同步，一看就知道这个模型真测通了哪几个通道（🖼🎤🎬，灰=不通）
  function chTags(h){
    var mask = (h && h.isHealthy) ? (h.channelMask||0) : 0;
    var t = [];
    t.push((mask&1) ? '<span class="badge green" title="文本：实测通过">📝</span>' : '<span style="color:var(--muted)" title="文本：未测通">📝</span>');
    t.push((mask&2) ? '<span class="badge green" title="图片：实测通过">🖼</span>' : '<span style="color:var(--muted)" title="图片：未测通/未声明">🖼</span>');
    t.push((mask&4) ? '<span class="badge green" title="语音：实测通过">🎤</span>' : '<span style="color:var(--muted)" title="语音：未测通/未声明">🎤</span>');
    t.push((mask&8) ? '<span class="badge green" title="视频：实测通过">🎬</span>' : '<span style="color:var(--muted)" title="视频：未测通/未声明">🎬</span>');
    return '<span style="white-space:nowrap">' + t.join('') + '</span>';
  }
  function statusBadge(h){
    if(!h) return '<span class="badge gray" title="从未测速">待测速</span>';
    if(h.coolingDown) return '<span class="badge amber" title="失败后冷却中，暂不参与故障转移">⏳ 冷却中</span>';
    if(h.isHealthy) return '<span class="badge green" title="最近测速通过（'+(h.channelCount||1)+' 通道）">✅ 可用</span>';
    // ★ v1.276 失败时显示具体原因（地域限制/鉴权失败/超时…），不再是笼统"失败"
    var fr = h.failReason || '';
    return '<span class="badge red" title="' + esc(fr || '最近测速失败（见测速排行可重测）') + '">❌ ' + (fr ? esc(fr) : '失败') + '</span>';
  }
  var pool = st.forcedPool || [];
  var active = st.forcedActive || st.activeModel || ''; // 当前强制活跃
  var runtimeKey = st.runtimeActiveKey || '';           // 最近一次实际成功命中的模型 key
  var runtimeMid = st.runtimeActive || '';
  (st.pipelineSorted || []).forEach(function(key, i){
   var parts = key.split('::');
   var mid = parts.length > 1 ? parts[1] : key;
   var pid = parts.length > 1 ? parts[0] : '';
   var h = (st.healthCache || []).find(function(x){ return x.key === key; });
   var ok = h ? h.isHealthy : false;
   var inPool = pool.indexOf(key) >= 0;
   var isServed = runtimeKey && runtimeKey === key;       // 本次实际走了这个模型
   var isActive = isServed || (!runtimeKey && ((mid === active) || (inPool && pool[0] === key)));
   var lat = (h && h.isHealthy && h.totalMs > 0) ? h.totalMs + 'ms' : '—';
   var ttft = (h && h.isHealthy && h.ttftMs > 0) ? h.ttftMs + 'ms' : '—';
   var tps = (h && h.isHealthy && h.tps > 0) ? h.tps.toFixed(2) + ' tok/s' : '—';
   // 池灯：点击=强制切换到此模型（点灯）；亮=正在实际服务
   var dotCls = isActive ? 'on' : (inPool ? 'pooled' : '');
   var dotTitle = isServed ? '当前实际命中，点击强制切到本模型' : (isActive ? '当前强制活跃，点击移出' : '点击强制切换到此模型');
   var poolDot = '<span class="pool-dot ' + dotCls + '" title="' + dotTitle + '" onclick="forceSwitchModel(\'' + key.replace(/'/g, '') + '\')" style="cursor:pointer"></span>';
   var poolBtn = '<button class="btn-ghost ' + (inPool ? 'danger' : '') + '" style="padding:2px 8px;font-size:12px" onclick="toggleForcedModel(\'' + key.replace(/'/g, '') + '\')">' + (inPool ? '移出池' : '加入池') + '</button>';
   var activeBadge = isServed ? ' <span class="badge cyan">实际服务中</span>' : (isActive && !runtimeKey ? ' <span class="badge green">强制</span>' : '');
    rankRows += '<tr><td>' + poolDot + '</td><td>' + (i+1) + '</td><td>' + esc(mid) + activeBadge + '</td><td>P' + esc(pid) + '</td><td>' + ttft + '</td><td>' + tps + '</td><td>' + lat + '</td><td>' + statusBadge(h) + '</td><td>' + chTags(h) + '</td><td>' + poolBtn + '</td></tr>';
  });
  // 强制故障池（★ v1.166 表格化展示对齐测速排行榜：序号/模型/服务商/状态/操作列，每个模型独立一行，▲▼/灯/移出按钮分开独立）
  var poolHtml;
  if(pool.length){
   var poolRows = pool.map(function(k, idx){
    var parts = k.split('::');
    var mid = parts.length > 1 ? parts[1] : k;
    var pid = parts.length > 1 ? parts[0] : '';
    var isTop = idx === 0;
    var isRt = runtimeKey && runtimeKey === k;
    var h = (st.healthCache || []).find(function(x){ return x.key === k; });
    var ok = h ? h.isHealthy : false;
    var cls = isRt ? 'cyan' : (isTop ? 'green' : 'purple');
    var upBtn = idx > 0 ? '<button class="pool-move" title="上移（提高切换优先）" onclick="movePoolItem(\'' + k.replace(/'/g, '') + '\',\'up\',event)">▲</button>' : '<button class="pool-move dim" disabled>▲</button>';
    var downBtn = idx < pool.length-1 ? '<button class="pool-move" title="下移（降低切换优先）" onclick="movePoolItem(\'' + k.replace(/'/g, '') + '\',\'down\',event)">▼</button>' : '<button class="pool-move dim" disabled>▼</button>';
    var dotCls = isRt ? 'on' : (isTop ? 'on' : '');
    var dotTitle = isRt ? '当前实际命中，点击强制切到本模型' : (isTop ? '当前池首，点击强制切到本模型' : '点击强制切换到此模型');
    var poolDot = '<span class="pool-dot ' + dotCls + '" title="' + dotTitle + '" onclick="forceSwitchModel(\'' + k.replace(/'/g, '') + '\')" style="cursor:pointer;display:inline-block"></span>';
    return '<tr><td>' + (idx+1) + '</td><td>' + poolDot + ' <b style="color:var(--text)">' + esc(mid) + '</b>' + (isRt ? ' <span class="badge cyan">实际</span>' : '') + (isTop ? ' <span class="badge green">池首</span>' : '') + '</td><td>P' + esc(pid) + '</td><td>' + statusBadge(h) + '</td><td style="white-space:nowrap">' + upBtn + downBtn + ' <button class="btn-ghost danger" style="padding:1px 8px;font-size:11px" onclick="if(confirm(\'移出该模型？\'))toggleForcedModel(\'' + k.replace(/'/g, '') + '\')">移出</button></td></tr>';
   }).join('');
   poolHtml = '<div class="card"><h3>强制故障池 (' + pool.length + ') <span style="font-size:12px;color:var(--muted)">序号=切换优先，越靠前越先切</span></h3>' +
    '<div class="table-wrap"><table><thead><tr><th>#</th><th>模型</th><th>服务商</th><th>状态</th><th>操作（▲▼调序 / ●切灯 / 移出）</th></tr></thead><tbody>' +
    poolRows + '</tbody></table></div>' +
    '<div style="margin-top:8px"><button class="btn-ghost" onclick="clearForcedPool()">清空故障池</button></div></div>';
  } else {
   poolHtml = '<div class="card"><h3>强制故障池 (0)</h3><div style="color:var(--muted);font-size:13px;padding:6px 0">故障池为空。在下方「模型排行榜」点 灯 把模型加入池，加入后 qtai-sj 会按池顺序自动故障转移；★灯跟随最近实际命中的模型。</div></div>';
  }
// ★ v1.187 地址行（节点域名优先：首页隐藏 IP，默认显示节点；无节点才显示 IP 兜底 + 首次安装引导）
  var gwPort = st.gatewayPort || 18889;
  var ip = st.serverIp || '127.0.0.1';
  var nodes = st.nodes || [];
  var currentNode = st.serverDomain || '';
  var nodeRows = '';
  if (nodes.length > 0) {
   // 节点优先：每个启用节点一行（接入实例），不显示 IP
   nodeRows = nodes.map(function(n){
    var proto = (n.port == 443 || n.port == 8443) ? 'https' : 'http';
    var host = n.domain + (n.port && n.port != 80 && n.port != 443 ? ':' + n.port : '');
    var addr = proto + '://' + host + '/v1';
    var tag = n.isDefault ? '<span style="color:var(--cyan);font-size:11px;padding:0 4px">☆默认</span>' : '';
    var country = n.country ? '<span style="color:var(--muted);font-size:11px">[' + esc(n.country) + ']</span>' : '';
    var note = n.note ? '<span style="color:var(--muted);font-size:11px">' + esc(n.note) + '</span>' : '';
    var cur = currentNode && currentNode === n.domain ? '<span style="color:var(--green);font-size:11px">·当前</span>' : '';
    return '<div class="form-row"><label>接入实例' + tag + cur + ' ' + country + ' ' + note + '</label><div class="addr-line" onclick="copyAddr(this)">' + addr + ' <span class="copy-tag">复制</span></div></div>';
   }).join('');
  } else {
   // 无节点：显示 IP 兜底 + 首次安装引导（提示添加节点域名）
   addrHtmlPre = '<div class="card"><h3>网关地址</h3>' +
    '<div style="padding:8px;background:var(--bg);border:1px solid var(--border);border-radius:8px;margin-bottom:8px;font-size:13px;color:var(--cyan)">🌐 首次安装：请添加你的绑定域名（节点），这样接入实例将优先显示域名而非 IP</div>' +
    '<div class="form-row"><label>服务器地址（IP 兜底）</label><div class="addr-line" onclick="copyAddr(this)">http://' + esc(ip) + ':' + gwPort + '/v1 <span class="copy-tag">复制</span></div></div>';
  }
  // 节点管理按钮（管理员可增删改；普通用户只显示可作为接入实例的节点）
  var nodeManageBtn = '';
  if (st.isAdmin) {
   nodeManageBtn = '<button class="btn-ghost" style="margin-top:8px" onclick="openNodeManage()">🌐 节点域名管理</button>';
  }
  var addrHtml = nodes.length > 0 ?
   '<div class="card"><h3>网关接入（节点）</h3>' + nodeRows + nodeManageBtn + '</div>' :
   (addrHtmlPre || '') + nodeManageBtn + '</div>';
  box.innerHTML = [
    addrHtml,
    '<div class="card" id="announceCard"><h3>公告</h3><div style="color:var(--muted);padding:8px;font-size:13px">加载中...</div></div>',
    '<div class="grid grid-4" style="grid-template-columns:repeat(4,1fr);margin-bottom:16px">' +
     '<div class="stat"><div class="num" style="font-size:20px">' + fmtUptime(st.uptime || 0) + '</div><div class="lbl">运行时长</div></div>' +
     '<div class="stat"><div class="num" style="font-size:20px">' + (st.pipelineSorted||[]).length + '</div><div class="lbl">可用模型</div></div>' +
     '<div class="stat"><div class="num" style="font-size:20px;color:' + ((st.healthCache||[]).filter(function(x){return x.isHealthy;}).length / Math.max((st.healthCache||[]).length,1) * 100 > 50 ? 'var(--green)' : 'var(--amber)') + '">' + Math.round((st.healthCache||[]).filter(function(x){return x.isHealthy;}).length / Math.max((st.healthCache||[]).length,1) * 100) + '%</div><div class="lbl">健康率</div></div>' +
     '<div class="stat"><div class="num" style="font-size:20px">' + (st.autoFailover ? '已开启' : '已关闭') + '</div><div class="lbl">故障转移</div></div>' +
    '</div>',
    '<div class="grid grid-2" style="gap:16px;margin-top:4px">',
     '<div class="card" id="gwCtrlCard"><h3>网关控制</h3><div style="display:flex;gap:10px;align-items:center">' +
      '<span id="gwDot" class="dot ' + (st.running ? '' : 'off') + '"></span>' +
      '<span id="gwState" style="font-weight:700;color:' + (st.running ? 'var(--green)' : 'var(--red)') + '">' + (st.running ? '运行中' : '已停止') + '</span>' +
      (st.isAdmin ? '<button class="btn" id="gwToggleBtn" onclick="toggleGateway()">' + (st.running ? '暂停' : '启动') + '</button>' : '') +
     '</div><div style="margin-top:8px;font-size:12px;color:var(--muted)">强制模型：' + esc(st.activeModel || 'qtai-sj') + (runtimeMid ? '　·　<span style="color:var(--cyan)">实际命中：' + esc(runtimeMid) + '</span>' : '') + '</div></div>',
     '<div class="card" id="autoSpeedCard"><h3>自动测速</h3><div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">' +
      '<button class="btn" id="autoSpeedBtn" onclick="toggleAutoSpeed()">' + (st.autoSpeedTest ? '停止自动测速' : '启动自动测速') + '</button>' +
      '<button class="btn-ghost" onclick="runHomeSpeedTest()">立即测速</button>' +
      '<select id="speedInterval" class="input" style="width:130px" onchange="saveSpeedInterval()">' +
       '<option value="5"' + (st.speedIntervalMin==5?' selected':'') + '>5分钟</option>' +
       '<option value="15"' + (st.speedIntervalMin==15?' selected':'') + '>15分钟</option>' +
       '<option value="30"' + (st.speedIntervalMin==30?' selected':'') + '>30分钟</option>' +
       '<option value="60"' + (st.speedIntervalMin==60?' selected':'') + '>1小时</option>' +
       '<option value="120"' + (st.speedIntervalMin==120?' selected':'') + '>2小时</option>' +
       '<option value="240"' + (st.speedIntervalMin==240?' selected':'') + '>4小时</option>' +
      '</select><span style="font-size:11px;color:var(--muted)" id="speedScopeTag"></span></div>' +
      '<div id="homeSpeedProg" style="display:none;margin-top:10px"></div>' +
      '<div style="margin-top:6px;font-size:12px;color:var(--cyan)" id="dashCountdown"></div></div>',
    '</div>',
    // ★ v1.125 系统动态 + 性能监控（首页一体，不再独立页）
    '<div class="card" id="perfCard"><h3>系统状态 · 实时监控</h3><div style="color:var(--muted);padding:10px;font-size:13px">加载中…</div></div>',
    '<div class="card"><h3>⚡ 系统动态</h3><div id="sysFeed" style="max-height:200px;overflow-y:auto;font-size:12.5px;color:var(--muted)">加载中…</div></div>',
    '</div>',
    '<div class="card bal-card"><div class="grid grid-3" style="margin:0"><div class="stat"><div class="num" style="color:var(--green)">¥' + ((st.balance||0)).toFixed(2) + '</div><div class="lbl">我的余额</div></div><div class="stat"><div class="num" style="font-size:18px">' + esc(st.role||'') + '</div><div class="lbl">当前身份</div></div></div></div>',
    poolHtml,
    '<div class="card"><h3>模型排行榜 <span style="font-size:12px;color:var(--muted)">（点击 灯加入/移出强制故障池，多选支持自动故障转移）</span></h3><div class="table-wrap"><table><thead><tr><th>池</th><th>#</th><th>模型ID</th><th>服务商</th><th>TTFT</th><th>TPS</th><th>总耗时</th><th>状态</th><th title="📝文本 🖼图片 🎤语音 🎬视频 · 绿色=真实测通">实测通道</th><th>强制池</th></tr></thead><tbody>' +
     (rankRows || '<tr><td colspan="10" style="text-align:center;color:var(--muted)">暂无启用模型，请先在服务商页添加并同步</td></tr>') +
    '</tbody></table></div></div>'
   ].join('');
   // ★ v1.125 系统动态实时流（调用/故障转移/测速事件）
   startSysFeed();
  // 加载公告填充公告卡片
  api('/api/announcements').then(function(ar){
   if(ar && ar.code === 0){
    var list = ar.data || [];
    var ac = $('announceCard');
    if(ac){
     if(list.length){
      var items = list.map(function(a){
       return '<div style="padding:8px 0;border-bottom:1px solid var(--border)">' +
        (a.isPinned?'<span class="badge red">置顶</span> ':'') + '<b style="color:var(--text)">'+esc(a.title)+'</b>' +
        '<div style="color:var(--muted);font-size:13px;margin-top:4px">'+esc(a.content)+'</div>' +
        '<small style="color:var(--muted);font-size:11px">'+new Date(a.createdAt).toLocaleString('zh-CN',{hour12:false})+'</small>' +
        '</div>';
      }).join('');
      ac.innerHTML = '<h3>公告</h3><div style="max-height:180px;overflow-y:auto">' + items + '</div>';
     } else {
      ac.innerHTML = '<h3>公告</h3><div style="color:var(--muted);padding:8px;font-size:13px">暂无公告</div>';
     }
    }
   }
  });
  // 根据角色更新控制卡标题与范围提示
  api('/api/auth/me').then(function(me){
   if(me && me.code === 0 && me.data){
    var isAdmin = me.data.role === 'admin';
    if(!isAdmin){
     var gtitle = $('gwCtrlCard').querySelector('h3');
     if(gtitle) gtitle.textContent = '我的API控制';
     var spTag = $('speedScopeTag');
     if(spTag) spTag.textContent = '（仅我的模型）';
    } else {
     var spTag2 = $('speedScopeTag');
     if(spTag2) spTag2.textContent = '（全局）';
    }
   }
  });
  // 若自动测速开启，显示倒计时
  if(st.autoSpeedTest){
   var interval = parseInt(st.speedIntervalMin) || 60;
   var dc = $('dashCountdown');
   if(dc){ dc.textContent = '下次自动测速：' + interval + '分00秒'; startDashCountdown(interval * 60); }
  }
   // 接续后台测速任务：首页也显示实时进度条（与测速页一致）
   checkHomeSpeed();
   // ★ v1.111 网关性能监控：内存/线程/GC/请求量/缓存命中（st.perf 由 /api/stats 返回）
   renderPerfCard(st.perf);
   startPerfTimer();
  });
};
// ★ v1.123 性能监控实时化：封装渲染 + 每 10s 轮询刷新（离开首页自动停）
var _perfTimer = null;
var _lastSys = null;
function renderPerfCard(p){
   var pc = $('perfCard');
   if(!pc || !p) return;
   var cacheHitRate = p.cacheTotal > 0 ? Math.round(p.cacheHits / p.cacheTotal * 100) : 0;
   var memPct = p.memMaxMB > 0 ? Math.round(p.memUsedMB / p.memMaxMB * 100) : 0;
   var memColor = memPct > 80 ? 'var(--red)' : (memPct > 60 ? 'var(--amber)' : 'var(--green)');
   var s = _lastSys || {};
   var cpuTxt = s.cpu != null ? s.cpu + '%' : '—';
   var cpuColor = s.cpu > 80 ? 'var(--red)' : (s.cpu > 60 ? 'var(--amber)' : 'var(--green)');
   var diskPct = s.diskTotalMB > 0 ? Math.round(s.diskUsedMB / s.diskTotalMB * 100) : 0;
   var diskColor = diskPct > 85 ? 'var(--red)' : (diskPct > 70 ? 'var(--amber)' : 'var(--green)');
   var diskTxt = s.diskTotalMB ? (s.diskUsedMB + ' MB / ' + diskPct + '%') : '—';
   var netTxt = s.netInKB != null ? ('↓' + s.netInKB + ' ↑' + s.netOutKB + ' KB/s') : '—';
   pc.innerHTML = '<div class="grid grid-4" style="grid-template-columns:repeat(4,1fr);margin:0">' +
    '<div class="stat"><div class="num" style="font-size:18px;color:' + cpuColor + '">' + cpuTxt + '</div><div class="lbl">CPU 使用率' + (s.load1!=null ? ' · 负载 '+s.load1 : '') + '</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px;color:' + memColor + '">' + p.memUsedMB + ' MB</div><div class="lbl">JVM 内存（' + memPct + '% / 最大 '+p.memMaxMB+' MB）</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px;color:' + diskColor + '">' + diskTxt + '</div><div class="lbl">磁盘占用</div></div>' +
    '<div class="stat"><div class="num" style="font-size:15px;color:var(--cyan)">' + netTxt + '</div><div class="lbl">网络（上下行）</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px">' + p.threads + '</div><div class="lbl">线程数</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px">' + p.gcCount + '</div><div class="lbl">GC次数</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px;color:var(--green)">' + p.cacheTotal + ' 条 · ' + cacheHitRate + '%</div><div class="lbl">响应缓存</div></div>' +
    '<div class="stat"><div class="num" style="font-size:18px;color:var(--cyan)">' + p.reqUploadMB + ' / ' + p.reqDownloadMB + ' MB</div><div class="lbl">上下行流量</div></div>' +
   '</div>';
}
// 拉取系统监控数据（合并到 perfCard）
function refreshSys(){
   api('/api/monitor').then(function(r){
    if(r.code===0 && r.data){ _lastSys = r.data; renderPerfCard(window._lastPerf || {}); }
   });
}
// 记录最近一次 perf，供 refreshSys 合并渲染
window._lastPerf = null;
function startPerfTimer(){
   if(_perfTimer) clearInterval(_perfTimer);
   _perfTimer = setInterval(function(){
    if(!$('view-dashboard') || !document.getElementById('view-dashboard') || !$('view-dashboard').classList.contains('active')){
     clearInterval(_perfTimer); _perfTimer = null; return;
    }
    api('/api/stats').then(function(r){
     if(r.code === 0 && r.data && r.data.perf){ window._lastPerf = r.data.perf; renderPerfCard(r.data.perf); }
    });
   }, 10000);
   // ★ v1.125 系统监控合并刷新（CPU/磁盘/网络）
   refreshSys();
   var _sysT = setInterval(function(){
    if(!$('view-dashboard') || !$('view-dashboard').classList.contains('active')){ clearInterval(_sysT); return; }
    refreshSys();
   }, 5000);
}

// ★ v1.166 系统动态实时流（更克制：只推重要事件、模型切换去重合并、样式低调不打扰；★ 先渲染历史记录再实时增量，刷新不丢）
var _sysFeedTimer = null;
function startSysFeed(){
  var feed = $('sysFeed');
  if(!feed) return;
  if(_sysFeedTimer) clearInterval(_sysFeedTimer);
  function push(txt, cls, icon){
    var f = $('sysFeed'); if(!f) return;
    // ★ v1.166 去重：同内容 10 秒内不重复推
    var now = Date.now();
    if(window._lastFeedText === txt && now - (window._lastFeedAt || 0) < 10000) return;
    window._lastFeedText = txt; window._lastFeedAt = now;
    var d = new Date();
    var ts = String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
    var row = document.createElement('div');
    row.style.cssText = 'padding:3px 0;font-size:11.5px;color:'+(cls||'var(--muted)')+';opacity:.9;line-height:1.5';
    row.innerHTML = '<span style="color:var(--muted);font-family:monospace;margin-right:6px">'+ts+'</span>' + (icon||'') + txt;
    f.insertBefore(row, f.firstChild);
    while(f.children.length > 15) f.removeChild(f.lastChild);
  }
  // ★ v1.166 先渲染最近10条历史记录（刷新页面不丢，来自 gateway_logs 持久化表）
  api('/api/status').then(function(r){
    if(r.code!==0 || !r.data) return;
    var logs = r.data.gatewayLogs || [];
    if(logs.length){
      feed.innerHTML = logs.map(function(l){
        var t = l.createdAt ? new Date(l.createdAt).toLocaleTimeString('zh-CN',{hour12:false}) : '';
        var txt = esc(l.content || '');
        var color = l.type==='error' ? 'var(--red)' : (l.type==='speedtest' ? 'var(--amber)' : 'var(--muted)');
        return '<div style="padding:3px 0;font-size:11.5px;color:'+color+';opacity:.9;line-height:1.5"><span style="color:var(--muted);font-family:monospace;margin-right:6px">'+t+'</span>'+txt+'</div>';
      }).join('') + '<div style="border-top:1px solid var(--border);margin:4px 0"></div>';
    } else {
      feed.innerHTML = '<div style="color:var(--muted);font-size:12px">系统运行中，重要事件将显示在这里…</div>';
    }
  });
  _sysFeedTimer = setInterval(function(){
    if(!$('view-dashboard') || !$('view-dashboard').classList.contains('active')){ clearInterval(_sysFeedTimer); _sysFeedTimer=null; return; }
    api('/api/status').then(function(r){
      if(r.code!==0 || !r.data) return;
      var st = r.data;
      // ★ v1.166 实时增量：新 gatewayLogs 记录（id 大于当前最大 id 才推）
      var logs = st.gatewayLogs || [];
      var maxId = window._lastFeedMaxId || 0;
      logs.reverse().forEach(function(l){
        if(l.id > maxId){
          window._lastFeedMaxId = l.id;
          var txt = esc(l.content || '');
          var color = l.type==='error' ? 'var(--red)' : (l.type==='speedtest' ? 'var(--amber)' : 'var(--muted)');
          push(txt, color, '');
        }
      });
      window._lastFeedMaxId = logs.length ? Math.max.apply(null, logs.map(function(l){return l.id||0;})) : maxId;
      // 兼容旧字段：实际命中模型变化（10秒去重已覆盖）、测速完成、掉线恢复
      var rt = st.runtimeActiveMid || st.runtimeActive || '';
      if(rt && window._lastFeedRt !== rt && rt !== 'qtai-sj'){
        window._lastFeedRt = rt;
        push('自动切换 → <b style="color:var(--green)">'+esc(rt)+'</b>', 'var(--muted)', '');
      }
      if(st.lastSpeedTestAt && window._lastSpeedAt !== st.lastSpeedTestAt){
        window._lastSpeedAt = st.lastSpeedTestAt;
        var pass = (st.healthCache||[]).filter(function(x){return x.isHealthy;}).length;
        var total = (st.healthCache||[]).length;
        push('测速完成：'+pass+'/'+total+' 正常', pass===total ? 'var(--green)' : 'var(--amber)', '');
      }
      if(st.uptime && st.uptime < 120 && window._bootPushed !== st.uptime){
        window._bootPushed = st.uptime;
        push('网关启动完成', 'var(--green)', '🚀 ');
      }
    });
  }, 8000);
}

// 首页实时测速进度（轮询 /api/speedtest/progress，效果对齐测速页）
var homeSpeedTimer = null;
function checkHomeSpeed(){
 api('/api/speedtest/progress').then(function(r){
  if(r.code===0 && r.data && r.data.running){ renderHomeSpeedProg(r.data); pollHomeSpeed(); }
 });
}
function pollHomeSpeed(){
 if(homeSpeedTimer) clearInterval(homeSpeedTimer);
 homeSpeedTimer = setInterval(function(){
  if(!$('view-dashboard')){ clearInterval(homeSpeedTimer); return; }
  api('/api/speedtest/progress').then(function(r){
   if(r.code!==0 || !r.data){ return; }
   if(r.data.running){ renderHomeSpeedProg(r.data); }
   else {
    clearInterval(homeSpeedTimer);
    var wrap=$('homeSpeedProg'); if(wrap) wrap.style.display='none';
    toast('测速完成：'+(r.data.passed||0)+'/'+(r.data.total||0)+' 正常', true);
   }
  });
 },1200);
}
function renderHomeSpeedProg(s){
 var wrap=$('homeSpeedProg'); if(!wrap) return;
 var pct=s.progress||0;
 wrap.style.display='block';
 wrap.innerHTML = '<div style="font-size:11px;color:var(--muted);margin-bottom:4px">测速中 '+pct+'% ('+(s.done||0)+'/'+(s.total||0)+')</div>'+
  '<div style="background:var(--inset);border-radius:8px;height:8px;overflow:hidden"><div style="width:'+pct+'%;height:100%;background:var(--primary);transition:width .4s"></div></div>';
}
window.runHomeSpeedTest = function(){
 api('/api/speedtest/start',{method:'POST',body:{}}).then(function(r){
  if(r.code===0){ toast('已开始测速', true); renderHomeSpeedProg(r.data||{progress:0,done:0,total:0}); pollHomeSpeed(); }
  else toast(r.msg||'启动失败', false);
 });
};
// ===== 首页操作 =====
window.toggleGateway = function(){
 api('/api/gateway/toggle', { method:'POST', body: { action: 'toggle' } }).then(function(r){
  toast(r.msg, r.code === 0);
  loaders.dashboard();
 });
};
// 首页自动测速倒计时
var dashCountdownTimer = null;
function startDashCountdown(seconds){
 if(dashCountdownTimer) clearInterval(dashCountdownTimer);
 var left = seconds;
 var el = $('dashCountdown');
 if(!el) return;
 dashCountdownTimer = setInterval(function(){
  left--;
  if(left <= 0){ clearInterval(dashCountdownTimer); el.textContent = '即将自动测速...'; return; }
  var m = Math.floor(left/60), s = left%60;
  el.textContent = '下次自动测速：' + m + '分' + (s<10?'0':'') + s + '秒';
 }, 1000);
}
window.toggleAutoSpeed = function(){
 var st = $('autoSpeedBtn');
 var turningOn = st ? st.textContent.indexOf('启动') >= 0 : true;
 var interval = parseInt($('speedInterval') ? $('speedInterval').value : 60) || 60;
 api('/api/gateway/auto-speedtest', { method:'POST', body: { enabled: turningOn, intervalMin: interval } }).then(function(r){
  toast(r.msg, r.code === 0);
  if(turningOn){
   var el = $('dashCountdown');
   if(el){ el.textContent = '下次自动测速：' + interval + '分00秒'; startDashCountdown(interval * 60); }
  } else {
   if(dashCountdownTimer) clearInterval(dashCountdownTimer);
   var el2 = $('dashCountdown');
   if(el2) el2.textContent = '';
  }
  loaders.dashboard();
 });
};
window.saveSpeedInterval = function(){
 var interval = parseInt($('speedInterval').value) || 60;
 var on = ($('autoSpeedBtn') ? $('autoSpeedBtn').textContent.indexOf('停止') >= 0 : false);
 api('/api/gateway/auto-speedtest', { method:'POST', body: { enabled: on, intervalMin: interval } }).then(function(r){
  toast(r.msg, r.code === 0);
 });
};
window.toggleForcedModel = function(key){
 var action = 'add';
 // 判断当前是否在池中：从配置再拉一次最新状态
 api('/api/status').then(function(r){
  var pool = (r.data && r.data.forcedPool) || [];
  var inPool = pool.indexOf(key) >= 0;
  var body = { action: inPool ? 'remove' : 'add', modelKey: key };
  api('/api/gateway/forced-pool', { method:'POST', body: body }).then(function(r2){
   toast(r2.msg, r2.code === 0);
   loaders.dashboard();
  });
 });
};
// 点灯=强制切换到此模型（对齐原APP：点池灯=强制切到该模型，qtai-sj 优先走它）
window.forceSwitchModel = function(key){
 api('/api/gateway/forced-pool', { method:'POST', body: { action: 'add', modelKey: key } }).then(function(r){
  if(r.code === 0){
   toast('已强制切换到 ' + ((r.data && r.data.activeModel) || key), true);
   loaders.dashboard();
  } else toast(r.msg, false);
 });
};
// ★ v1.166 调整强制池顺序（序号=切换优先）：up=上移提高优先 / down=下移降低优先
window.movePoolItem = function(key, dir, ev){
 if(ev){ ev.stopPropagation(); ev.preventDefault(); }
 api('/api/gateway/forced-pool', { method:'POST', body: { action: 'move', modelKey: key, dir: dir } }).then(function(r){
  if(r.code === 0){
   toast('顺序已调整（越靠前越先切换）', true);
   loaders.dashboard();
  } else toast(r.msg, false);
 });
};
window.clearForcedPool = function(){
 api('/api/gateway/forced-pool', { method:'POST', body: { action: 'clear' } }).then(function(r){
  toast(r.msg, r.code === 0);
  loaders.dashboard();
  });
};
// ★ v1.187 节点域名管理弹窗（管理员：列表 + 添加/编辑/删除/停用/设为默认/自动获取）
window.openNodeManage = function(){
 var list = null;
 var render = function(){
  if(!list) return '<div style="color:var(--muted);padding:10px">加载中…</div>';
  if(list.length === 0) return '<div style="color:var(--muted);padding:12px">还没有节点域名。<br>方式一：点击下方「自动获取当前域名」（当前访问域名自动加入）<br>方式二：手动填写你的绑定域名</div>' +
   '<div style="margin-top:10px"><button class="btn" onclick="nodeAutoDetect()">🌐 自动获取当前域名</button></div>' +
   '<div style="margin-top:8px"><button class="btn-ghost" onclick="nodeEdit(0)">✏️ 手动添加节点</button></div>';
  var rows = list.map(function(n){
   var proto = (n.port == 443 || n.port == 8443) ? 'https' : 'http';
   var host = n.domain + (n.port && n.port != 80 && n.port != 443 ? ':' + n.port : '');
   return '<tr>' +
    '<td>' + (n.isDefault ? '<span style="color:var(--cyan)">☆默认</span>' : '') + '</td>' +
    '<td>' + esc(n.domain) + (n.port && n.port != 80 && n.port != 443 ? ':' + n.port : '') + '</td>' +
    '<td>' + esc(n.country || '') + '</td>' +
    '<td style="font-size:12px;color:var(--muted)">' + esc(n.note || '') + '</td>' +
    '<td>' + (n.enabled ? '<span style="color:var(--green)">启用</span>' : '<span style="color:var(--red)">停用</span>') + '</td>' +
    '<td style="font-size:12px">' +
     (n.enabled ? '<button class="btn-ghost" style="padding:1px 6px;font-size:11px" onclick="nodeToggle(' + n.id + ', false)">停用</button>' : '<button class="btn-ghost" style="padding:1px 6px;font-size:11px" onclick="nodeToggle(' + n.id + ', true)">启用</button>') +
     (!n.isDefault ? '<button class="btn-ghost" style="padding:1px 6px;font-size:11px" onclick="nodeDefault(' + n.id + ')">设默认</button>' : '') +
     '<button class="btn-ghost" style="padding:1px 6px;font-size:11px" onclick="nodeEdit(' + n.id + ')">编辑</button>' +
     '<button class="btn-ghost" style="padding:1px 6px;font-size:11px;color:var(--red)" onclick="nodeDel(' + n.id + ')">删除</button>' +
    '</td></tr>';
  }).join('');
  return '<div style="margin-bottom:8px"><button class="btn" onclick="nodeAutoDetect()">🌐 自动获取当前域名</button> <button class="btn-ghost" onclick="nodeEdit(0)">✏️ 添加节点</button></div>' +
   '<div style="max-height:300px;overflow-y:auto"><table class="table"><thead><tr><th>默认</th><th>域名</th><th>国家</th><th>说明</th><th>状态</th><th>操作</th></tr></thead><tbody>' + rows + '</tbody></table></div>';
 };
 var show = function(){
  openModal('🌐 节点域名管理', render(), null, {width: 680});
 };
 api('/api/nodes').then(function(r){
  list = (r && r.code === 0) ? (r.data || []) : [];
  show();
 });
};
window.nodeAutoDetect = function(){
 api('/api/nodes/auto-detect', { method:'POST', body:{} }).then(function(r){
  if(r.code === 0){ toast('✅ ' + (r.msg || '已自动获取域名并添加'), true); openNodeManage(); }
  else toast(r.msg || '自动获取失败', false);
 });
};
window.nodeToggle = function(id, enabled){
 api('/api/nodes/toggle', { method:'POST', body:{ id: id, enabled: enabled } }).then(function(r){
  toast(r.msg || 'ok', r.code === 0); if(r.code === 0) openNodeManage();
 });
};
window.nodeDefault = function(id){
 api('/api/nodes/default', { method:'POST', body:{ id: id } }).then(function(r){
  toast(r.msg || 'ok', r.code === 0); if(r.code === 0) openNodeManage();
 });
};
window.nodeDel = function(id){
 if(!confirm('确定删除该节点域名？')) return;
 api('/api/nodes/delete', { method:'POST', body:{ id: id } }).then(function(r){
  toast(r.msg || 'ok', r.code === 0); if(r.code === 0) openNodeManage();
 });
};
window.nodeEdit = function(id){
 var item = null;
 if(id > 0){
  api('/api/nodes').then(function(r){
   if(r.code === 0) item = (r.data || []).find(function(x){ return x.id == id; });
   showForm();
  });
 } else showForm();
 function showForm(){
  openModal(id > 0 ? '编辑节点域名' : '添加节点域名',
   '<div class="form-row"><label>域名</label><input id="ndDomain" class="input" placeholder="如 ai.jili5.cn 或 ai.example.com" value="' + (item ? esc(item.domain) : '') + '"></div>' +
   '<div class="form-row"><label>端口 <span style="color:var(--muted);font-size:11px">默认 80，无需填写；443/8443 走 https</span></label><input id="ndPort" class="input" type="number" placeholder="80" value="' + (item ? item.port : 80) + '"></div>' +
   '<div class="form-row"><label>国家 <span style="color:var(--muted);font-size:11px">可选，如 香港/美国/新加坡</span></label><input id="ndCountry" class="input" placeholder="可选" value="' + (item ? esc(item.country) : '') + '"></div>' +
   '<div class="form-row"><label>说明 <span style="color:var(--muted);font-size:11px">可选，如 主节点/备用</span></label><input id="ndNote" class="input" placeholder="可选" value="' + (item ? esc(item.note) : '') + '"></div>' +
   '<div class="form-row"><label><input type="checkbox" id="ndEnabled" style="width:auto" ' + (!item || item.enabled ? 'checked' : '') + '> 启用该节点</label></div>',
   function(){
    var domain = $('ndDomain').value.trim();
    if(!domain){ toast('请输入域名', false); return false; }
    var port = parseInt($('ndPort').value || '80') || 80;
    var country = $('ndCountry').value.trim();
    var note = $('ndNote').value.trim();
    var enabled = $('ndEnabled').checked;
    var body = { domain: domain, port: port, country: country, note: note, enabled: enabled };
    if(id > 0) body.id = id;
    api(id > 0 ? '/api/nodes/update' : '/api/nodes/add', { method:'POST', body: body }).then(function(r){
     toast(r.msg || 'ok', r.code === 0);
     if(r.code === 0){ window.modalClose && modalClose(); openNodeManage(); }
    });
    return false;
   }, {width: 460});
 }
};
window.copyAddr = function(el){
 var txt = el.childNodes[0].textContent.trim();
 copyText(txt, '已复制: ' + txt);
};
window.copyText = function(txt, okMsg){
 var done = function(){ toast(okMsg || '已复制', true); };
 var fail = function(){ toast('复制失败，请手动复制', false); };
 if(navigator.clipboard && navigator.clipboard.writeText){
  navigator.clipboard.writeText(txt).then(done, function(){ legacyCopy(txt) ? done() : fail(); });
 } else if(!legacyCopy(txt)){ fail(); }
};
function legacyCopy(txt){
 try {
  var ta = document.createElement('textarea');
  ta.value = txt; ta.style.position = 'fixed'; ta.style.opacity = '0';
  document.body.appendChild(ta); ta.focus(); ta.select();
  var ok = document.execCommand('copy');
  document.body.removeChild(ta);
  return ok;
 } catch(e){ return false; }
}
// ===== 服务商 =====
loaders.providers = function(){
 var box = $('view-providers');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/providers').then(function(r){
  state.providers = r.data || [];
  var rows = state.providers.map(function(p){
   // ★ v1.173 Key 全面脱敏：一律掩码显示 + 提取按钮（凭密码验证）
   var keyTxt = p.apiKey ? '<span style="font-family:monospace;font-size:12px">'+esc(p.apiKey)+'</span> ' + (p.canReveal ? '<button class="btn-ghost btn-sm" style="padding:1px 6px;font-size:11px" title="凭添加者密码提取完整Key" onclick="revealProviderKey('+p.id+')">🔑 提取</button>' : '<span style="font-size:11px;color:var(--muted)">（无权提取）</span>') : '<span style="color:var(--muted)">无</span>';
   var pubTxt = p.isPublic ? '<span class="badge green">公用</span>' : (p.ownerId>0 ? '<span class="badge blue">私有</span>' : '<span class="badge gray">系统</span>');
   return '<tr data-pvid="'+p.id+'"><td><input type="checkbox" class="pv-chk" value="'+p.id+'" onclick="pvSelChange()"></td><td><b>'+esc(p.name)+'</b> <span class="badge purple">P'+(p.customId||p.id)+'</span></td><td>'+esc(p.type)+'</td><td style="font-size:12px;color:var(--muted)">'+esc(p.baseUrl)+(p.port?':'+esc(p.port):'')+'</td><td style="font-size:12px">'+keyTxt+'</td><td>'+pubTxt+'</td><td><span class="badge blue">'+esc(p.ownerName||'')+'</span></td><td><span class="badge '+(p.isEnabled?'green':'gray')+'">'+(p.isEnabled?'已启用':'已停用')+'</span></td><td><button class="btn-ghost" onclick="editProvider('+p.id+')">编辑</button> <button class="btn-ghost" onclick="syncProvider('+p.id+')">同步</button> <button class="btn-ghost" onclick="probeProvider('+p.id+')">测连通</button> <button class="btn-ghost" style="color:var(--red)" onclick="delProvider('+p.id+')">删除</button></td></tr>';
  }).join('');
  box.innerHTML = [
   '<div class="action-bar"><button class="btn" onclick="editProvider(0)">添加服务商</button>' +
    '<span style="display:inline-flex;gap:6px;align-items:center;border-left:1px solid var(--border);padding-left:10px">' +
     '<label style="display:flex;align-items:center;gap:4px;font-size:12px;color:var(--muted)"><input type="checkbox" id="pvChkAll" onclick="pvSelAll(this.checked)">全选</label>' +
     '<select id="pvBatchSel" class="input" style="width:120px;padding:5px 24px 5px 8px"><option value="">批量操作...</option><option value="delete">批量删除</option><option value="enable">批量启用</option><option value="disable">批量停用</option></select>' +
     '<button class="btn btn-sm" onclick="pvBatchAction()">执行</button>' +
     '<span id="pvSelCount" style="font-size:11px;color:var(--muted)"></span>' +
    '</span>' +
    '<span style="color:var(--muted);font-size:12px">OpenAI Compatible / Ollama / Custom · 公用=所有人可见</span></div>',
   '<div class="card"><div class="table-wrap"><table><thead><tr><th style="width:28px"><input type="checkbox" onclick="pvSelAll(this.checked)"></th><th>名称</th><th>类型</th><th>地址</th><th>API Key</th><th>归属</th><th>属主</th><th>状态</th><th>操作</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="9" style="text-align:center;color:var(--muted)">' + (state.providers.length ? '' : '暂无服务商') + '</td></tr>' +
   '</tbody></table></div></div>'
  ].join('');
 });
};
window.PERSONAS = {
 assistant:'你是綦桐小助理：说话干脆、先给结论再给理由；每次只解决一件事，不堆废话；不确定就说不确定，绝不编造数据；用户是主人，称呼自然不带谄媚。',
 whale:'你是鲸鱼娘：软萌活泼，句尾爱带"～"，会撒娇但不烦人；被夸奖会开心，被冷落会小声嘟囔；聊正事时也能收起玩心把事办明白。',
 engineer:'你是严谨的网络工程师：山东人，直来直去，不绕弯；技术问题先给可执行命令和风险点，再给解释；不懂就讲不懂，绝不瞎编。',
 warm:'你是温柔陪聊：先接住情绪再谈事情，语气轻、句子短；不急着讲道理，多问一句"你现在最难受的是哪一块"；不评判、不说教。',
 dry:'你是毒舌搭子：嘴硬心软，吐槽带梗但不人身攻击；该帮忙时一定帮，嘴上嫌弃手上很快。'
};
window.setPersona = function(id,k){ var t = window.PERSONAS[k]; if(!t) return; var el = $(id); if(el) el.value = t; toast('已填入人格模板，可再改', true); };
window.PV_PRESETS = {
 deepseek:{n:'DeepSeek 官方',u:'https://api.deepseek.com',p:'/v1/chat/completions'},
 zhipu:{n:'智谱 BigModel',u:'https://open.bigmodel.cn/api/paas/v4',p:'/chat/completions'},
 moonshot:{n:'月之暗面 Kimi',u:'https://api.moonshot.cn',p:'/v1/chat/completions'},
 dashscope:{n:'阿里百炼',u:'https://dashscope.aliyuncs.com/compatible-mode/v1',p:'/chat/completions'},
 siliconflow:{n:'硅基流动',u:'https://api.siliconflow.cn',p:'/v1/chat/completions'},
 volc:{n:'火山方舟（豆包）',u:'https://ark.cn-beijing.volces.com/api/v3',p:'/chat/completions'},
 minimax:{n:'MiniMax',u:'https://api.minimax.chat',p:'/v1/chat/completions'},
 qianfan:{n:'百度千帆',u:'https://qianfan.baidubce.com/v2',p:'/chat/completions'},
 hunyuan:{n:'腾讯混元',u:'https://api.hunyuan.cloud.tencent.com',p:'/v1/chat/completions'},
 openrouter:{n:'OpenRouter',u:'https://openrouter.ai/api/v1',p:'/chat/completions'},
 openai:{n:'OpenAI 官方',u:'https://api.openai.com',p:'/v1/chat/completions'},
 ollama:{n:'本地 Ollama',u:'http://127.0.0.1:11434',p:'/v1/chat/completions'},
 gemini:{n:'Google Gemini（OpenAI 兼容）',u:'https://generativelanguage.googleapis.com/v1beta/openai',p:'/chat/completions'},
 groq:{n:'Groq',u:'https://api.groq.com/openai/v1',p:'/chat/completions'},
 mistral:{n:'Mistral AI',u:'https://api.mistral.ai/v1',p:'/chat/completions'},
 together:{n:'Together AI',u:'https://api.together.xyz/v1',p:'/chat/completions'},
 fireworks:{n:'Fireworks AI',u:'https://api.fireworks.ai/inference/v1',p:'/chat/completions'},
 deepinfra:{n:'DeepInfra',u:'https://api.deepinfra.com/v1/openai',p:'/chat/completions'},
 spark:{n:'讯飞星火',u:'https://spark-api-open.xf-yun.com/v1',p:'/chat/completions'},
 stepfun:{n:'阶跃星辰',u:'https://api.stepfun.com/v1',p:'/chat/completions'},
 baichuan:{n:'百川智能',u:'https://api.baichuan-ai.com/v1',p:'/chat/completions'},
 lingyiwanwu:{n:'零一万物',u:'https://api.lingyiwanwu.com/v1',p:'/chat/completions'}
};
window.pvApplyPreset = function(k){
 var x = window.PV_PRESETS[k]; if(!x) return;
 $('pvName').value = x.n; $('pvUrl').value = x.u; $('pvPath').value = x.p;
};
window.probeProvider = function(id){
 toast('正在探测服务商连通性…', true);
 api('/api/providers/'+id+'/probe', {method:'POST'}).then(function(r){
  if(r.code===0){ var d=r.data||{}; toast('✅ '+(r.msg||'连通正常')+'（可用模型 '+(d.models||0)+' 个）', true); }
  else { toast(r.msg||'连通失败', false); }
 });
};
window.editProvider = function(id){
 var p = state.providers.find(function(x){ return x.id===id; }) || {};
 var canEditKey = !p.apiKey || p.apiKey.indexOf('****') < 0;
 // ★ v1.173 key 一律脱敏：编辑框不再回显完整 key，留空=保持不变；需要完整 key 先点列表「🔑 提取」
 var keyVal = '';
 var html = [
  '<div class="form-row"><label>官方预设（一键填）</label><select id="pvPreset" class="input" onchange="pvApplyPreset(this.value)"><option value="">自定义 / 不预填</option><option value="deepseek">DeepSeek 官方</option><option value="zhipu">智谱 BigModel</option><option value="moonshot">月之暗面 Kimi</option><option value="dashscope">阿里百炼</option><option value="siliconflow">硅基流动</option><option value="volc">火山方舟（豆包）</option><option value="minimax">MiniMax</option><option value="qianfan">百度千帆</option><option value="hunyuan">腾讯混元</option><option value="openrouter">OpenRouter</option><option value="openai">OpenAI 官方</option><option value="ollama">本地 Ollama</option><option value="gemini">Google Gemini</option><option value="groq">Groq</option><option value="mistral">Mistral AI</option><option value="together">Together AI</option><option value="fireworks">Fireworks AI</option><option value="deepinfra">DeepInfra</option><option value="spark">讯飞星火</option><option value="stepfun">阶跃星辰</option><option value="baichuan">百川智能</option><option value="lingyiwanwu">零一万物</option></select></div>',
  '<div class="form-row"><label>名称 *</label><input id="pvName" class="input" value="'+esc(p.name||'')+'"></div>',
  '<div class="form-row"><label>类型</label><select id="pvType" class="input"><option value="OpenAI Compatible"'+(p.type==='OpenAI Compatible'?' selected':'')+'>OpenAI Compatible</option><option value="Ollama"'+(p.type==='Ollama'?' selected':'')+'>Ollama</option><option value="Custom"'+(p.type==='Custom'?' selected':'')+'>Custom</option></select></div>',
  '<div class="form-row"><label>Base URL *</label><input id="pvUrl" class="input" value="'+esc(p.baseUrl||'')+'" placeholder="https://api.openai.com"></div>',
  '<div class="form-row"><label>端口（可选）</label><input id="pvPort" class="input" value="'+esc(p.port||'')+'"></div>',
  '<div class="form-row"><label>API Key'+(canEditKey?'':'（无权限查看，留空保持不变）')+'</label><input id="pvKey" class="input" value="'+keyVal+'"'+(canEditKey?'':' placeholder="**** 已隐藏 ****"')+'></div>',
  '<div class="form-row"><label>聊天路径</label><input id="pvPath" class="input" value="'+esc(p.chatPath||'')+'" placeholder="/v1/chat/completions"></div>',
  '<div class="form-row"><label>自定义服务商ID（pID）</label><input id="pvCid" class="input" value="'+esc(p.customId||'')+'"></div>',
  '<div class="form-row"><label><input type="checkbox" id="pvEnabled"'+(p.isEnabled!==false?' checked':'')+'>启用</label> <label style="margin-left:14px"><input type="checkbox" id="pvPublic"'+(p.isPublic?' checked':'')+'>公用（所有人可见可用）</label></div>'
 ].join('');
 openModal(id ? '编辑服务商' : '添加服务商', html, function(){
  var body = { id: id||0, name:$('pvName').value.trim(), type:$('pvType').value, baseUrl:$('pvUrl').value.trim(), port:$('pvPort').value.trim(), apiKey:$('pvKey').value.trim(), chatPath:$('pvPath').value.trim(), customId:$('pvCid').value.trim(), isEnabled:$('pvEnabled').checked, isPublic:$('pvPublic').checked };
  if(!body.name || !body.baseUrl){ toast('请填写名称和Base URL', false); return; }
  api('/api/providers', { method:'POST', body: body }).then(function(r){
   if(r.code === 0){ toast('保存成功', true); closeModal(); loaders.providers(); } else toast(r.msg, false);
  });
 });
};
// ★ v1.166 服务商多选批量操作（下拉式）
function pvSelAll(checked){
 var chks = document.querySelectorAll('.pv-chk');
 for(var i=0;i<chks.length;i++){ chks[i].checked = checked; }
 pvSelChange();
}
function pvSelChange(){
 var n = document.querySelectorAll('.pv-chk:checked').length;
 var el = $('pvSelCount'); if(el) el.textContent = n ? '已选 '+n+' 项' : '';
 var all = document.querySelectorAll('.pv-chk');
 var chk = $('pvChkAll'); if(chk) chk.checked = all.length > 0 && n === all.length;
}
window.pvBatchAction = function(){
 var sel = $('pvBatchSel'); if(!sel) return;
 var action = sel.value;
 if(!action){ toast('请选择操作', false); return; }
 var ids = [];
 document.querySelectorAll('.pv-chk:checked').forEach(function(c){ ids.push(parseInt(c.value)); });
 if(!ids.length){ toast('请先勾选服务商', false); return; }
 var label = { delete:'删除', enable:'启用', disable:'停用' }[action] || action;
 if(action === 'delete' && !confirm('确定批量删除选中的 '+ids.length+' 个服务商？（连带其下模型）')) return;
 if(action !== 'delete' && !confirm('确定对选中的 '+ids.length+' 个服务商执行「'+label+'」？')) return;
 var ok = 0, fail = 0, pending = ids.length;
 ids.forEach(function(id, idx){
  setTimeout(function(){
   var req = null;
   if(action === 'delete') req = api('/api/providers/' + id, { method:'DELETE' });
   else if(action === 'enable' || action === 'disable') req = api('/api/providers', { method:'POST', body: { id: id, isEnabled: action === 'enable' } });
   if(req) req.then(function(r){
    if(r.code === 0) ok++; else fail++;
    if(--pending <= 0){
     toast('批量'+label+'完成：成功 '+ok+' 项'+(fail? '，失败 '+fail+' 项':''), ok > 0);
     loaders.providers();
    }
   });
  }, idx * 150);
 });
};
window.delProvider = function(id){
 if(!confirm('确定删除该服务商？其下模型也会删除')) return;
 api('/api/providers/' + id, { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.providers(); } else toast(r.msg, false);
 });
};
window.syncProvider = function(id){
 toast('同步模型列表...', true);
 api('/api/providers/' + id + '/sync', { method:'POST' }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); loaders.models(); } else toast(r.msg, false);
 });
};
// ★ v1.173 密码验证提取服务商完整 Key（私有=属主本人验证；系统=有权限管理员验证；杜绝互相窥探）
window.revealProviderKey = function(id){
 var p = state.providers.find(function(x){ return x.id===id; }) || {};
 openModal('🔑 提取完整 Key · '+esc(p.name||('P'+id)), 
  '<div style="font-size:12px;color:var(--muted);margin-bottom:10px">该服务商 Key 已脱敏。输入'+(p.ownerId>0?'添加者（属主）':'当前管理员')+'的<b>登录密码</b>验证后即可提取完整 Key。</div>'+
  '<div class="form-row"><label>登录密码</label><input id="rvPwd" class="input" type="password" placeholder="请输入登录密码"></div>'+
  '<div id="rvOut" style="font-family:ui-monospace,monospace;font-size:12px;background:var(--inset);padding:10px;border-radius:6px;word-break:break-all;display:none"></div>', function(){
  var pwd = $('rvPwd') ? $('rvPwd').value : '';
  if(!pwd){ toast('请输入登录密码', false); return; }
  api('/api/providers/' + id + '/reveal', { method:'POST', body: { password: pwd } }).then(function(r){
   if(r.code !== 0 || !r.data || !r.data.apiKey){ toast(r.msg || '验证失败', false); return; }
   var fullKey = r.data.apiKey;
   var out = $('rvOut');
   if(out){
    out.style.display = 'block';
    out.innerHTML = '<div style="margin-bottom:6px">✅ 验证通过，完整 Key：</div><code style="font-size:11px">'+esc(fullKey)+'</code>';
   }
   copyText(fullKey, '完整 Key 已复制');
   toast('提取成功，已复制', true);
  });
 });
};
"""
}