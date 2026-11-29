package com.qitong.gateway

/** 后台 JS 第二部分：模型 + 测速 + 聊天 */
object AdminJs2 {
  fun js(): String = """
// ===== 模型 =====
loaders.models = function(){
 var box = $('view-models');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 var incHidden = localStorage.getItem('qt_models_includeHidden') === '1';
 Promise.all([api('/api/models' + (incHidden ? '?includeHidden=1' : '')), api('/api/providers')]).then(function(res){
  state.models = res[0].data || []; state.providers = res[1].data || [];
  var pmap = {}; state.providers.forEach(function(p){ var pLabel = (p.customId||'') ? p.customId : ('P'+p.id); pmap[p.id] = pLabel + ' ' + p.name; });
   var rows = state.models.map(function(m){
    var enBtn = '<button class="btn-ghost ' + (m.isEnabled ? '' : 'danger') + '" style="padding:2px 8px;font-size:12px" onclick="toggleModel(' + m.id + ')">' + (m.isEnabled ? '停用' : '启用') + '</button>';
    // ★ v1.173 按用户隐藏按钮（仅对自己生效）
    var hideBtn = m.hidden
     ? '<button class="btn-ghost" style="padding:2px 8px;font-size:12px;color:var(--green)" title="已对你隐藏，点击恢复显示" onclick="toggleModelHidden(' + m.id + ',false)">恢复显示</button>'
     : '<button class="btn-ghost" style="padding:2px 8px;font-size:12px" title="隐藏后仅你自己看不到该模型" onclick="toggleModelHidden(' + m.id + ',true)">隐藏</button>';
    var pubTxt = m.isPublic ? '<span class="badge green">公用</span>' : (m.ownerId>0 ? '<span class="badge blue">私有</span>' : '<span class="badge gray">系统</span>');
    var priceNum = Number(m.price);
    var priceTxt = priceNum === -1 ? '<span class="badge green">永久免费</span>' : (priceNum > 0 ? ('¥'+priceNum+'/M') : '<span style="color:var(--muted)">默认价</span>');
    var auTxt = (m.authorizedNames||'') ? '<span class="badge purple">'+esc(m.authorizedNames)+'</span>' : (m.isPublic ? '<span style="color:var(--muted)">—</span>' : '<span class="badge gray">仅属主</span>');
    var key = m.providerId + '::' + m.modelId;
    return '<tr id="mdRow-' + esc(key) + '" data-key="' + esc(key) + '">' +
     '<td><input type="checkbox" class="md-chk" value="'+m.id+'" onclick="mdSelChange()"></td>'+
     '<td>'+(m.isEnabled?'<span class="badge green">启用</span>':'<span class="badge gray">停用</span>')+'</td>'+
     '<td>'+esc(m.modelId)+'</td><td>'+esc(m.displayName)+(m.customAlias?' <span class="badge purple">'+esc(m.customAlias)+'</span>':'')+'</td>'+
     '<td><span class="badge blue">'+esc(pmap[m.providerId]||('P'+m.providerId))+'</span></td>'+
     '<td>'+pubTxt+'</td><td><span class="badge blue">'+esc(m.ownerName||'')+'</span></td>'+
     '<td>'+priceTxt+'</td><td>'+(m.isDefault?'<span class="badge green">默认</span>':'')+'</td><td style="font-size:12px">'+m.contextWindow+'</td>'+
     '<td style="font-size:11px;max-width:140px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+auTxt+'</td>'+
     '<td class="md-health" style="min-width:90px"><span class="badge gray">未测</span></td>'+
     '<td>'+(m.supportsVision?'<span title="支持图片理解">🖼</span> ':'')+(m.supportsAudio?'<span title="支持语音">🎤</span> ':'')+(m.supportsVideo?'<span title="支持视频">🎬</span> ':'')+enBtn+'</td>'+
'<td style="white-space:nowrap"><button class="btn-ghost btn-sm md-test-btn" onclick="testOneModel('+m.providerId+',\''+esc(m.modelId)+'\',\''+esc(key)+'\')">测速</button> '+
      '<button class="btn-ghost btn-sm" style="color:var(--cyan)" onclick="tryModel('+m.id+',\''+esc(m.modelId)+'\',\''+esc(m.displayName)+'\')">试用</button> '+
      '<button class="btn-ghost" onclick="editModel('+m.id+')">编辑</button> '+hideBtn+' <button class="btn-ghost" style="color:var(--red)" onclick="delModel('+m.id+')">删除</button></td></tr>';
   }).join('');
   box.innerHTML = [
'<div class="action-bar">',
      '<button class="btn" onclick="editModel(0)">手动添加模型</button>',
      '<button class="btn" style="color:#fff" onclick="loadModelAliases()">🏷️ 显示名管理</button>',
      '<label style="display:flex;align-items:center;gap:4px;font-size:13px;color:var(--muted);cursor:pointer" title="显示你已隐藏的模型"><input type="checkbox" id="mdShowHidden" '+(incHidden?'checked':'')+' onchange="mdToggleShowHidden()">显示已隐藏</label>',
     // ★ v1.166 多选批量操作（下拉式）
     '<span style="border-left:1px solid var(--border);padding-left:10px;display:inline-flex;gap:6px;align-items:center">' +
      '<label style="display:flex;align-items:center;gap:4px;font-size:12px;color:var(--muted)"><input type="checkbox" id="mdChkAll" onclick="mdSelAll(this.checked)">全选</label>' +
      '<select id="mdBatchSel" class="input" style="width:140px;padding:5px 24px 5px 8px"><option value="">批量操作...</option><option value="enable">批量启用</option><option value="disable">批量停用</option><option value="public">批量设公用</option><option value="hide">批量隐藏</option><option value="unhide">批量恢复</option><option value="delete">批量删除</option></select>' +
      '<button class="btn btn-sm" onclick="mdBatchAction()">执行</button>' +
      '<span id="mdSelCount" style="font-size:11px;color:var(--muted)"></span>' +
     '</span>',
     '<span style="color:var(--muted);font-size:12px">点每行「测速」单测该模型；批量测速请到「测速排行」页（含自动启停）</span>',
    '</div>',
    '<div class="card"><div class="table-wrap"><table><thead><tr><th style="width:28px"><input type="checkbox" id="mdChkAllH" onclick="mdSelAll(this.checked)"></th><th>状态</th><th>模型ID</th><th>显示名</th><th>服务商</th><th>归属</th><th>属主</th><th>价格</th><th>默认</th><th>上下文</th><th>授权用户</th><th>健康</th><th>启停</th><th>操作</th></tr></thead><tbody>' +
    rows + '<tr><td colspan="14" style="text-align:center;color:var(--muted)">' + (state.models.length ? '' : '暂无模型') + '</td></tr>' +
    '</tbody></table></div></div>'
   ].join('');
   // ★ v1.231 批量测速统一到「测速排行」页，模型页不再轮询进度
   // 加载已有健康缓存显示到每行（测过的不再显示"未测"）
   api('/api/speedtest/health').then(function(rr){
    if(rr.code!==0 || !rr.data) return;
    var hmap = {};
    (rr.data||[]).forEach(function(h){ hmap[h.providerId+'::'+h.modelId] = h; });
    state.models.forEach(function(m){
     var key = m.providerId+'::'+m.modelId;
     var h = hmap[key];
     var row = document.getElementById('mdRow-' + key);
     if(!row || !h) return;
     var health = row.querySelector('.md-health'); if(!health) return;
     if(h.isHealthy){
      var tps = h.tps>0 ? h.tps.toFixed(1)+'t/s ' : '';
      health.innerHTML = '<span class="badge green" title="TTFT '+(h.ttftMs||0)+'ms / 总 '+(h.totalMs||0)+'ms">正常 '+tps+(h.totalMs||0)+'ms</span>';
     } else {
      health.innerHTML = '<span class="badge red">失败</span>';
     }
    });
   });
  });
 };
// ★ v1.166 Playground 在线试用：选模型→输入→流式试玩
// ★ v1.230 修复试用卡死：fetch 加 20s 超时（AbortController），请求挂起不再永远"正在请求模型"
var tryModelAbort = null;
window.tryModel = function(id, modelId, displayName){
  var mid = modelId;
  var html =
   '<div style="font-size:12px;color:var(--muted);margin-bottom:10px">在线试用模型 <b style="color:var(--cyan)">'+esc(displayName||mid)+'</b>（'+esc(mid)+'）— 走网关真实转发</div>'+
   '<div class="form-row"><label>输入内容（对模型说的话）</label><textarea class="input" id="tryInput" rows="3" placeholder="例如：用一句话介绍你自己">你好</textarea></div>'+
   '<div id="tryResult" style="font-family:ui-monospace,monospace;font-size:12px;background:var(--inset);padding:10px;border-radius:6px;max-height:260px;overflow-y:auto;white-space:pre-wrap;word-break:break-all;min-height:60px">等待试玩…</div>';
  openModal('🧪 在线试用 · '+esc(displayName||mid), html, function(){
   var inp = $('tryInput'); if(!inp){ toast('输入框不存在', false); return; }
   var msg = inp.value.trim(); if(!msg){ toast('请输入内容', false); return; }
   var out = $('tryResult'); if(out) out.innerHTML = '⏳ 正在请求模型…（20秒无响应将自动超时）';
   var body = JSON.stringify({ model: mid, messages: [{role:'user', content: msg}], stream: true });
    // 用 fetch 流式读取 /api/chat/stream（已登录鉴权 + SSE 透传）
    // ★ v1.170 修复 401：该接口强制 requireAuth，必须带 Bearer token（与聊天页一致），否则 401
    // ★ v1.230 加 20s AbortController：试用请求挂起时不再无限等"正在请求模型"，超时明确报错
    tryModelAbort = (typeof AbortController !== 'undefined') ? new AbortController() : null;
    var tryTimer = tryModelAbort ? setTimeout(function(){ try{ tryModelAbort.abort(); }catch(e){} }, 20000) : null;
    fetch('/api/chat/stream', { method:'POST', headers:{'Content-Type':'application/json','Authorization':'Bearer ' + token}, body: body, signal: tryModelAbort ? tryModelAbort.signal : undefined })
    .then(function(res){
     if(!res.ok){ out.innerHTML = '❌ HTTP '+res.status; return; }
     var reader = res.body.getReader();
     var decoder = new TextDecoder();
     var acc = '';
     function pump(){
      return reader.read().then(function(r){
       if(r.done){ if(!acc.trim()) out.innerHTML += '\\n✅ 完成（无内容）'; return; }
       acc += decoder.decode(r.value, {stream:true});
       // 解析 SSE：data: {...}
       var lines = acc.split('\\n');
       acc = lines.pop() || '';
       lines.forEach(function(ln){
        if(ln.indexOf('data:') !== 0) return;
        var payload = ln.slice(5).trim();
        if(!payload || payload === '[DONE]') return;
        try{
         var j = JSON.parse(payload);
         var delta = (j.choices && j.choices[0] && j.choices[0].delta && j.choices[0].delta.content) || '';
         if(delta){ out.innerHTML += delta; out.scrollTop = out.scrollHeight; }
        }catch(e){}
       });
       return pump();
      }).catch(function(e){ out.innerHTML += '\\n❌ 流读取失败：'+esc(e.message||e); });
     }
     return pump();
    }).catch(function(e){
      if(tryModelAbort && tryModelAbort.signal && tryModelAbort.signal.aborted){
        out.innerHTML = '❌ 请求超时（20秒无响应）。模型可能未启用、或该模型/服务商当前不可用。';
      } else {
        out.innerHTML = '❌ 请求失败：'+esc(e.message||e);
      }
    }).finally(function(){ if(tryTimer) clearTimeout(tryTimer); });
  });
};
// ★ v1.170 模型自定义显示名（对外别名）管理：/api/model-mappings（管理员=全局全部；普通用户=全局+自己的）
var modelAliasLoaded = false;
window.loadModelAliases = function(){
  api('/api/model-mappings').then(function(r){
    if(r.code!==0){ toast(r.msg||'加载失败', false); return; }
    var list = (r.data||[]).filter(function(x){ return x.enabled; });
    var rows = list.length ? list.map(function(mp){
      return '<tr><td><input style="width:130px" class="input" value="'+esc(mp.alias)+'" data-k="'+esc(mp.alias)+'" id="maAlias-'+esc(mp.alias)+'"></td>'+
       '<td><input style="width:220px" class="input" value="'+esc(mp.targets)+'" id="maTargets-'+esc(mp.alias)+'" placeholder="真实模型名 或 P1::modelId, P2::modelId"></td>'+
       '<td style="font-size:11px;color:var(--muted)">'+(mp.ownerId>0?'<span class="badge blue">我的</span>':'<span class="badge purple">全局</span>')+'</td>'+
       '<td><button class="btn-ghost btn-sm" onclick="saveModelAlias(\''+esc(mp.alias)+'\')">保存</button> <button class="btn-ghost btn-sm" style="color:var(--red)" onclick="delModelAlias(\''+esc(mp.alias)+'\')">删除</button></td></tr>';
    }).join('') : '<tr><td colspan="4" style="text-align:center;color:var(--muted)">暂无显示名，下方添加</td></tr>';
    var html =
     '<div style="font-size:12px;color:var(--muted);margin-bottom:8px">对外别名：外部 APP 拉 /v1/models 看到的模型名就是「显示名」；用显示名请求会自动转发到右侧真实模型。'+(window._qtIsAdmin?'':'（管理员映射全局共享，普通用户仅自己可见可用）')+'</div>'+
     '<div class="table-wrap" style="max-height:280px;overflow-y:auto"><table><thead><tr><th>显示名（别名）</th><th>转发到真实模型</th><th>归属</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div>'+
     '<div class="form-row" style="margin-top:10px"><label>新增显示名（外部看到的模型名）</label><input class="input" id="maNewAlias" placeholder="例如：DeepSeek 免费"></div>'+
     '<div class="form-row"><label>转发到（真实模型ID 或 P编号::模型ID，多个用逗号按序故障转移）</label><input class="input" id="maNewTargets" placeholder="例如：deepseek-chat 或 1::deepseek-chat"></div>';
    openModal('🏷️ 模型显示名管理', html, function(){
      var a = ($('maNewAlias').value||'').trim(); var t = ($('maNewTargets').value||'').trim();
      if(!a || !t){ toast('显示名和真实模型不能为空', false); return; }
      api('/api/model-mappings', { method:'POST', body:{ alias:a, targets:t, enabled:true } }).then(function(r){
        if(r.code===0){ toast('已保存显示名 '+a, true); closeModal(); loadModelAliases(); }
        else toast(r.msg||'保存失败（可能已被他人占用）', false);
      });
    });
  }).catch(function(){ toast('加载失败', false); });
};
window.saveModelAlias = function(oldAlias){
  var a = ($('maAlias-'+oldAlias).value||'').trim(); var t = ($('maTargets-'+oldAlias).value||'').trim();
  if(!a || !t){ toast('显示名和真实模型不能为空', false); return; }
  // 改名=删旧建新
  var doSave = function(alias, targets){
    api('/api/model-mappings', { method:'POST', body:{ alias:alias, targets:targets, enabled:true } }).then(function(r){
      if(r.code===0){ toast('已保存', true); closeModal(); loadModelAliases(); }
      else toast(r.msg||'保存失败（可能已被他人占用）', false);
    });
  };
  if(a !== oldAlias){
    api('/api/model-mappings/'+encodeURIComponent(oldAlias), { method:'DELETE' }).then(function(r2){
      if(r2.code===0) doSave(a, t); else toast('删除旧名失败', false);
    });
  } else doSave(a, t);
};
window.delModelAlias = function(alias){
  api('/api/model-mappings/'+encodeURIComponent(alias), { method:'DELETE' }).then(function(r){
    if(r.code===0){ toast('已删除', true); closeModal(); loadModelAliases(); }
    else toast(r.msg||'删除失败', false);
  });
};
// 单模型测速：点某行「测速」按钮直接测
window.testOneModel = function(providerId, modelId, key){
  var row = document.getElementById('mdRow-' + key);
  var health = row ? row.querySelector('.md-health') : null;
  var btn = row ? row.querySelector('.md-test-btn') : null;
  if(btn) btn.disabled = true;
  if(health) health.innerHTML = '<span class="badge amber">测速中…</span>';
  api('/api/speedtest/one', { method:'POST', body:{ providerId:providerId, modelId:modelId } }).then(function(r){
   if(btn) btn.disabled = false;
   if(r.code!==0){ if(health) health.innerHTML = '<span class="badge red">失败</span>'; toast(r.msg||'测速失败', false); return; }
   var h = r.data || {};
   if(health){
    if(h.isHealthy){
     var tps = h.tps>0 ? h.tps.toFixed(1)+'t/s ' : '';
     health.innerHTML = '<span class="badge green" title="TTFT '+(h.ttftMs||0)+'ms / 总 '+(h.totalMs||0)+'ms">正常 '+tps+(h.totalMs||0)+'ms</span>';
     } else {
      // ★ v1.276 显示具体失败原因（地域限制/鉴权失败/限流等），不再是笼统"失败"
      var fr = h.failReason || '不可用';
      health.innerHTML = '<span class="badge red" title="'+esc(h.msg||fr)+'">'+esc(fr)+'</span>';
     }
    }
   });
 };
// ★ v1.231 模型页轮询已移除（批量测速统一到「测速排行」页，模型页仅保留每行健康展示）
// ★ v1.166 模型多选批量操作（下拉式：选操作→执行）
function mdSelAll(checked){
 var chks = document.querySelectorAll('.md-chk');
 for(var i=0;i<chks.length;i++){ chks[i].checked = checked; }
 mdSelChange();
}
function mdSelChange(){
 var n = document.querySelectorAll('.md-chk:checked').length;
 var el = $('mdSelCount'); if(el) el.textContent = n ? '已选 '+n+' 项' : '';
 var all = document.querySelectorAll('.md-chk');
 var allChk = $('mdChkAll'); if(allChk) allChk.checked = all.length > 0 && n === all.length;
 var allChkH = $('mdChkAllH'); if(allChkH) allChkH.checked = all.length > 0 && n === all.length;
}
function mdGetSelected(){
 var ids = [];
 document.querySelectorAll('.md-chk:checked').forEach(function(c){ ids.push(parseInt(c.value)); });
 return ids;
}
window.mdBatchAction = function(){
 var sel = $('mdBatchSel'); if(!sel) return;
 var action = sel.value;
 if(!action || action === ''){ toast('请选择操作', false); return; }
 window.mdBatch(action);
};
window.mdBatch = function(action){
 var ids = mdGetSelected();
 if(!ids.length){ toast('请先勾选模型', false); return; }
 var label = { enable:'批量启用', disable:'批量停用', public:'批量设公用', hide:'批量隐藏', unhide:'批量恢复', delete:'批量删除' }[action] || action;
 if(action === 'delete' && !confirm('确定批量删除选中的 '+ids.length+' 个模型？')) return;
 if(action !== 'delete' && !confirm('确定对选中的 '+ids.length+' 个模型执行「'+label+'」？')) return;
 // 批量操作：串行调单接口（简单可靠）
 var ok = 0, fail = 0;
 var pending = ids.length;
 ids.forEach(function(id, idx){
  setTimeout(function(){
   var req = null;
   if(action === 'delete') req = api('/api/models/' + id, { method:'DELETE' });
   else if(action === 'enable' || action === 'disable') req = api('/api/models/toggle', { method:'POST', body: { id: id, enabled: action === 'enable' } });
   else if(action === 'hide' || action === 'unhide') req = api('/api/models/hide', { method:'POST', body: { id: id, hidden: action === 'hide' } });
   else if(action === 'public') {
    var m = state.models.find(function(x){ return x.id===id; });
    req = api('/api/models', { method:'POST', body: { id: id, providerId: m.providerId, modelId: m.modelId, displayName: m.displayName, isEnabled: m.isEnabled, isPublic: true, isDefault: m.isDefault, customAlias: m.customAlias, contextWindow: m.contextWindow, price: m.price, authorizedUsers: JSON.stringify(m.authorizedUsers||[]), supportsVision: m.supportsVision, supportsAudio: m.supportsAudio, supportsVideo: m.supportsVideo } });
   }
   if(req) req.then(function(r){
    if(r.code === 0) ok++; else fail++;
    if(--pending <= 0){
     toast('批量'+label+'完成：成功 '+ok+' 项'+(fail? '，失败 '+fail+' 项':''), ok > 0);
     loaders.models();
    }
   });
  }, idx * 150); // 串行 150ms 间隔避免风暴
 });
};
// 行内启停（对齐原APP toggleModel）
window.toggleModel = function(id){
 api('/api/models/toggle', { method:'POST', body: { id: id } }).then(function(r){
  toast(r.msg, r.code === 0);
  loaders.models();
 });
};
// ★ v1.173 模型按用户隐藏/恢复（仅对自己生效，非全局）
window.toggleModelHidden = function(id, hidden){
 api('/api/models/hide', { method:'POST', body: { id: id, hidden: hidden } }).then(function(r){
  toast(r.msg, r.code === 0);
  if(r.code === 0) loaders.models();
 });
};
// ★ v1.173 「显示已隐藏」开关：切换 includeHidden 并重载
window.mdToggleShowHidden = function(){
 var cb = $('mdShowHidden');
 localStorage.setItem('qt_models_includeHidden', cb && cb.checked ? '1' : '0');
 loaders.models();
};
// ★ v1.231 模型页「自动全部测速」已移除（统一到测速排行页，含自动启停开关）
window.editModel = function(id){
 var m = state.models.find(function(x){ return x.id===id; }) || {};
 var opts = state.providers.map(function(p){ return '<option value="'+p.id+'"'+(p.id===m.providerId?' selected':'')+'>'+esc(p.name)+'</option>'; }).join('');
 var curAu = (m.authorizedUsers||[]).map(function(u){ return String(u); });
 // ★ v1.105 动态拉用户列表做授权多选（管理员可用；普通用户只能选自己=无意义，隐藏）
 api('/api/users').then(function(ur){
  var users = (ur && ur.data) || [];
  var userOpts = users.map(function(u){ return '<option value="'+u.id+'"'+(curAu.indexOf(String(u.id))>=0?' selected':'')+'>'+esc(u.username)+(u.displayName?' ('+esc(u.displayName)+')':'')+'</option>'; }).join('');
  var auRow = userOpts ? '<div class="form-row"><label>授权用户（Ctrl多选：仅这些人+属主可见可用，独立收费）</label><select id="mdAu" class="input" multiple size="5">'+userOpts+'</select><small style="color:var(--muted)">选中的用户可单独使用该定制模型；配合单价实现独立收费；不选=仅属主私有</small></div>' : '';
  var html = [
   '<div class="form-row"><label>服务商 *</label><select id="mdProv" class="input">'+(opts||'<option value="0">请先添加服务商</option>')+'</select></div>',
   '<div class="form-row"><label>模型ID *</label><input id="mdId" class="input" value="'+esc(m.modelId||'')+'" placeholder="如 gpt-4o"></div>',
   '<div class="form-row"><label>显示名</label><input id="mdName" class="input" value="'+esc(m.displayName||'')+'"></div>',
   '<div class="form-row"><label>自定义别名</label><input id="mdAlias" class="input" value="'+esc(m.customAlias||'')+'"></div>',
   '<div class="form-row"><label>上下文窗口</label><input id="mdCtx" class="input" type="number" value="'+(m.contextWindow||4096)+'"></div>',
   '<div class="form-row"><label>单价（元/百万Token）</label><div style="display:flex;gap:6px;align-items:center"><input id="mdPrice" class="input" type="number" step="0.1" value="'+(Number(m.price)===0?0:(m.price||0))+'"><button class="btn-ghost btn-sm" type="button" onclick="$(&#39;mdPrice&#39;).value=-1;">永久免费 -1</button><button class="btn-ghost btn-sm" type="button" onclick="$(&#39;mdPrice&#39;).value=0;">按默认价 0</button><button class="btn-ghost btn-sm" type="button" onclick="$(&#39;mdPrice&#39;).value=1;">收费 1元/M</button></div><small style="color:var(--muted)">-1=永久免费（不扣余额、不套计费规则）；0=自动按内置价格表；正数=独立收费</small></div>',
   auRow,
   '<div class="form-row"><label><input type="checkbox" id="mdEnabled"'+(m.isEnabled!==false?' checked':'')+'>启用</label> <label style="margin-left:12px"><input type="checkbox" id="mdPublic"'+(m.isPublic?' checked':'')+'>公用（所有用户可见可用）</label> <label style="margin-left:12px"><input type="checkbox" id="mdDefault"'+(m.isDefault?' checked':'')+'>默认</label></div>'+
   '<div class="form-row"><label style="font-size:12px;color:var(--muted)">多模态能力（影响自动切换：多模态请求优先选支持该能力的模型）</label><div>'+
   '<label style="margin-right:12px"><input type="checkbox" id="mdVision"'+(m.supportsVision?' checked':'')+'> 🖼 图片理解</label>'+
   '<label style="margin-right:12px"><input type="checkbox" id="mdAudio"'+(m.supportsAudio?' checked':'')+'> 🎤 语音</label>'+
   '<label><input type="checkbox" id="mdVideo"'+(m.supportsVideo?' checked':'')+'> 🎬 视频</label></div></div>'
  ].join('');
  openModal(id ? '编辑模型' : '添加模型', html, function(){
   var body = { id:id||0, providerId:parseInt($('mdProv').value)||0, modelId:$('mdId').value.trim(), displayName:$('mdName').value.trim()||$('mdId').value.trim(), customAlias:$('mdAlias').value.trim(), contextWindow:parseInt($('mdCtx').value)||4096, price:parseFloat($('mdPrice').value)||0, isEnabled:$('mdEnabled').checked, isPublic:$('mdPublic').checked, isDefault:$('mdDefault').checked, authorizedUsers: JSON.stringify(Array.from($('mdAu')?$('mdAu').selectedOptions:[]).map(function(o){ return parseInt(o.value); })),
    supportsVision: $('mdVision') ? $('mdVision').checked : false,
    supportsAudio: $('mdAudio') ? $('mdAudio').checked : false,
    supportsVideo: $('mdVideo') ? $('mdVideo').checked : false };
   if(!body.modelId){ toast('请填写模型ID', false); return; }
   api('/api/models', { method:'POST', body: body }).then(function(r){
    if(r.code === 0){ toast('保存成功', true); closeModal(); loaders.models(); } else toast(r.msg, false);
   });
  });
 });
};
window.delModel = function(id){
 if(!confirm('确定删除该模型？')) return;
 api('/api/models/' + id, { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.models(); } else toast(r.msg, false);
 });
};
// ===== 测速（后台逐模型测速 + 进度条，离开页面也在跑） =====
var speedTestActive = false;
var speedPollTimer = null;
loaders.speedtest = function(){
  // ★ v1.230 测速自动启停：两个独立复选框（失败自动停用 / 可用自动启用），选项持久化到 localStorage
  var autoClose = localStorage.getItem('stAutoClose') !== '0';
  var autoEnable = localStorage.getItem('stAutoEnable') !== '0'; // 默认开（兼容旧行为：通过自动启用）
  $('view-speedtest').innerHTML = '<div class="action-bar" style="flex-wrap:wrap;gap:8px">' +
    '<button class="btn" id="stRunBtn" onclick="runSpeedTest()">▶ 开始批量测速</button>' +
    '<button class="btn-ghost danger" id="stStopBtn" onclick="stopSpeedTest()" style="display:none">⏹ 停止测速</button>' +
    '<button class="btn" style="color:#fff;background:var(--green)" onclick="restoreUsableModels()" title="全量测速，测速通过的自动启用（修复误杀）">♻️ 一键恢复可用模型</button>' +
    '<button class="btn-ghost" onclick="loadSpeedModels()">刷新列表</button>' +
    '<label style="color:var(--muted);font-size:13px;display:inline-flex;align-items:center;gap:4px;margin-left:6px"><input type="checkbox" id="stAutoClose" '+(autoClose?'checked':'')+' onchange="localStorage.setItem(\'stAutoClose\', this.checked?\'1\':\'0\')">失败自动停用</label>' +
    '<label style="color:var(--muted);font-size:13px;display:inline-flex;align-items:center;gap:4px;margin-left:6px"><input type="checkbox" id="stAutoEnable" '+(autoEnable?'checked':'')+' onchange="localStorage.setItem(\'stAutoEnable\', this.checked?\'1\':\'0\')">可用自动启用</label>' +
    '</div>' +
    // ★ v1.268 实时状态条：测速中/完成/停止 一目了然（已测 X/Y · 正常 N · 失败 M）
    '<div id="stStatusBar" class="card" style="padding:10px 14px;margin-bottom:10px;font-size:13px;color:var(--muted)">就绪（点「开始批量测速」跑全部已启用模型）</div>' +
    '<div class="card" id="stCard"><div style="text-align:center;color:var(--muted);padding:30px">加载模型列表...</div></div>' +
    '<div class="card" id="foCard" style="margin-top:16px"><h3>🔀 故障切换</h3><div style="color:var(--muted);padding:10px">加载中…</div></div>';
  // 先渲染待测列表，再检查是否有后台任务在跑 → 有则继续轮询
  loadSpeedModels();
  checkSpeedTask();
  loadFailoverStatus();
};
// ★ v1.268 测速状态条更新
window.stStatus = function(html){
  var bar = $('stStatusBar'); if(bar) bar.innerHTML = html;
  var runBtn = $('stRunBtn'), stopBtn = $('stStopBtn');
  if(runBtn && stopBtn){
    if(speedTestActive){ runBtn.style.display='none'; stopBtn.style.display=''; }
    else { runBtn.style.display=''; stopBtn.style.display='none'; }
  }
};
// ★ v1.268 停止测速
window.stopSpeedTest = function(){
  api('/api/speedtest/stop', { method:'POST', body:{} }).then(function(r){
    speedTestActive = false;
    if(speedPollTimer){ clearInterval(speedPollTimer); speedPollTimer=null; }
    stStatus('<span style="color:var(--amber)">⏹ 已停止测速</span>（已跑完的模型结果已保存）');
    toast(r.code===0?(r.msg||'已停止'):(r.msg||'停止失败'), r.code===0);
    loadSpeedModels();
  });
};
window.loadFailoverStatus = function(){
  var box = $('foCard'); if(!box) return;
  api('/api/failover/status').then(function(r){
    if(r.code !== 0){ box.innerHTML = '<h3>🔀 故障切换</h3><div style="color:var(--red);padding:10px">'+esc(r.msg||'加载失败')+'</div>'; return; }
    var d = r.data || {};
    var auto = !!d.autoFailover;
    var best = (d.best && d.best.bestModelKey) ? d.best.bestModelKey : '未测速';
    var cands = (d.healthyCandidates||[]).map(function(h){
      var key = h.providerId + '::' + h.modelId;
      return '<div style="display:flex;align-items:center;gap:8px;padding:6px 0;border-bottom:1px solid var(--line)">' +
        '<span style="flex:1;font-size:13px">'+esc(key)+' <span class="badge green">正常</span>'+(h.ttftMs>=0?'<small style="color:var(--muted)"> 首字 '+h.ttftMs+'ms</small>':'')+'</span>' +
        '<button class="btn-sm btn-ghost" onclick="foSwitch(\''+esc(key)+'\')">切到此模型</button></div>';
    }).join('') || '<div style="color:var(--muted);font-size:13px;padding:8px 0">暂无健康候选，先跑一次测速</div>';
    box.innerHTML = '<h3>🔀 故障切换 <span style="font-size:12px;color:var(--muted);font-weight:normal">自动切换 '+(auto?'已开启':'已关闭')+'</span></h3>' +
      '<div class="action-bar"><label style="font-size:13px;display:inline-flex;align-items:center;gap:6px"><input type="checkbox" id="foAuto" '+(auto?'checked':'')+' onchange="foToggle(this.checked)">自动故障转移</label>' +
      '<button class="btn-ghost btn-sm" onclick="loadFailoverStatus()">刷新状态</button></div>' +
      '<div style="font-size:13px;line-height:2">当前活跃：<b>'+esc(d.activeModelKey||'qtai-sj 自动')+'</b><br>当前最优链路：<b>'+esc(best)+'</b><br>强制池：'+esc((d.forcedPool||[]).join(' → ')||'空')+'<br>健康 '+d.healthyCount+' 个 / 失败 '+d.failingCount+' 个 / 已启用 '+d.enabledModels+' 个</div>' +
      '<div style="margin-top:10px;font-size:12px;color:var(--muted)">健康候选（点按钮手动切活跃）</div>' + cands;
  });
};
window.foToggle = function(en){
  api('/api/failover/toggle',{method:'POST',body:{enabled:!!en}}).then(function(r){ toast(r.msg, r.code===0); loadFailoverStatus(); });
};
window.foSwitch = function(key){
  if(!confirm('确定把活跃模型切换到 '+key+' ？')) return;
  api('/api/failover/switch',{method:'POST',body:{modelKey:key}}).then(function(r){ toast(r.msg, r.code===0); loadFailoverStatus(); });
};
// 检查后台测速任务（离开页面回来也能接续）
function checkSpeedTask(){
  api('/api/speedtest/progress').then(function(r){
    if(r.code === 0 && r.data){
      var s = r.data;
      if(s.running){ speedTestActive = true; pollSpeedProgress(); }
      else if((s.results||[]).length){ renderSpeedResults(s); }
    }
  });
}
// 加载待测模型列表（默认全部显示为"待测速"；★v1.231 有上次测速结果直接显示，保留上次状况）
function loadSpeedModels(){
  api('/api/speedtest/models').then(function(r){
    if(r.code !== 0){ toast(r.msg, false); return; }
    var models = r.data || [];
    var rows = models.map(function(m){
      var key = m.providerId + '::' + m.modelId;
      var last = m.lastCheckTime > 0;
      var lastSt = '';
      if(last){
        lastSt = (m.lastHealthy
          ? '<span class="badge green" title="上次 '+new Date(m.lastCheckTime).toLocaleString()+'">正常'+(m.lastTotalMs>0?' '+m.lastTotalMs+'ms':'')+'</span>'
          : '<span class="badge red" title="上次 '+new Date(m.lastCheckTime).toLocaleString()+'">失败</span>');
      } else {
        lastSt = '<span class="badge gray">未测过</span>';
      }
      // ★ v1.262 模态标记；★v1.273 改为「按实测结果打勾」：只有真实测通的通道才亮，未测/未通显示暗灰
      //   mask 位：1=文本 2=图片 4=语音 8=视频（后端 healthCache.channelMask）
      var mk = (last && m.lastHealthy) ? (m.lastChannelMask||0) : 0;
      var modText  = (mk&1) ? '<span class="badge green" title="文本通道：实测通过">📝</span>' : (last ? '<span class="badge red" title="文本通道：实测失败">📝</span>' : '<span style="color:var(--muted)" title="文本通道：未测">📝</span>');
      var modImg   = !m.supportsVision ? '<span style="color:var(--muted)" title="该模型未声明图片能力">—</span>'
                     : ((mk&2) ? '<span class="badge green" title="图片通道：实测通过">🖼</span>' : '<span class="badge red" title="图片通道：实测不通（声明支持但上游不接受）">🖼</span>');
      var modAudio = !m.supportsAudio ? '<span style="color:var(--muted)" title="该模型未声明语音能力">—</span>'
                     : ((mk&4) ? '<span class="badge green" title="语音通道：实测通过">🎤</span>' : '<span class="badge red" title="语音通道：实测不通（声明支持但上游不接受）">🎤</span>');
      var modVideo = !m.supportsVideo ? '<span style="color:var(--muted)" title="该模型未声明视频能力">—</span>'
                     : ((mk&8) ? '<span class="badge green" title="视频通道：实测通过">🎬</span>' : '<span class="badge red" title="视频通道：实测不通（声明支持但上游不接受）">🎬</span>');
      // ★ v1.270 通道数只认「真实测速通过」的结果（不再按能力声明虚算，避免测速失败还显示 N通道）
      var cc = (last && m.lastHealthy) ? (m.lastChannelCount||1) : 0;
      var modSummary = cc>0
        ? '<span class="badge '+(cc>=3?'green':(cc>=2?'cyan':'blue'))+'" title="最近一次测速实际通过 '+cc+' 个通道（文本/图片/语音/视频任一即可正常调用）">✅'+cc+'通道</span>'
        : '<span style="color:var(--muted)" title="尚未测速或全通道失败">—通道</span>';
      // ★ v1.268 启用/停用可点击（双向都生效：传当前状态给 speedToggleModel）
      var enBtn = '<button class="btn-ghost '+(m.enabled?'':'danger')+'" style="padding:2px 8px;font-size:12px" onclick="speedToggleModel('+m.id+','+(m.enabled?'true':'false')+')">'+(m.enabled?'✅ 已启用':'⛔ 已停用')+'</button>';
      // ★ v1.268 状态列：结合模态能力 + 最近测速结果，判断"能不能用"
      var usable = last && m.lastHealthy;
      var stateCell;
      if(!last) stateCell = '<span class="badge gray">未测速</span>';
      else if(usable) stateCell = '<span class="badge green">✅ 可用·'+cc+'通道</span>';
      else stateCell = '<span class="badge red" title="'+esc(m.lastFailReason||'全通道不可用')+'">❌ '+(m.lastFailReason?esc(m.lastFailReason):'测速失败')+'</span>';
      return '<tr id="stRow-'+esc(key)+'" data-key="'+esc(key)+'"><td>'+esc(m.displayName||m.modelId)+'</td><td>'+esc(m.modelId)+'</td><td><span class="badge blue">'+esc(m.providerName||('P'+m.providerId))+'</span></td><td>'+enBtn+'</td><td style="white-space:nowrap">'+modText+modImg+modAudio+modVideo+' '+modSummary+'</td><td>'+stateCell+'</td><td class="st-ttft">'+(last&&m.lastHealthy&&m.lastTtftMs>0?m.lastTtftMs+'ms':'—')+'</td><td class="st-tps">'+(last&&m.lastHealthy&&m.lastTps>0?m.lastTps.toFixed(2)+' tok/s':'—')+'</td><td class="st-total">'+(last&&m.lastHealthy&&m.lastTotalMs>0?m.lastTotalMs+'ms':'—')+'</td></tr>';
    }).join('');
    $('stCard').innerHTML = '<div class="table-wrap"><table><thead><tr><th>显示名</th><th>模型ID</th><th>服务商</th><th>启停</th><th>模态通道</th><th>可用状态</th><th>TTFT</th><th>TPS</th><th>总耗时</th></tr></thead><tbody>' +
      rows + '<tr><td colspan="9" style="text-align:center;color:var(--muted)">' + (models.length ? '' : '暂无模型，请先在模型页启用或添加') + '</td></tr>' +
      '</tbody></table></div>';
  });
}
// ★ v1.262 测速排行行内启停；★v1.268 修复：原来从 state.models 找模型（测速页没加载该数据）→ m 恒 undefined → target 恒 true → 只能启用不能停用。
//   现在直接用按钮上携带的 data-enabled 属性判断当前真实状态，双向都生效。
window.speedToggleModel = function(id, curEnabled){
  var target = !curEnabled;
  api('/api/models/toggle', { method:'POST', body:{ id:id, enabled:target } }).then(function(r){
    if(r.code === 0){ toast(target?'已启用':'已停用', true); loadSpeedModels(); }
    else toast(r.msg||'操作失败', false);
  });
};
// 渲染进度条 + 轮询后台任务结果
function pollSpeedProgress(){
  if(speedPollTimer) clearInterval(speedPollTimer);
  // 确保有进度条容器
  if(!$('stProgWrap')){
    var stCard = $('stCard');
    if(stCard){
      var progBar = document.createElement('div');
      progBar.id = 'stProgWrap';
      progBar.style.cssText = 'margin-bottom:12px;background:var(--inset);border-radius:8px;height:8px;overflow:hidden;position:relative';
      progBar.innerHTML = '<div id="stProgFill" style="width:0%;height:100%;background:var(--primary);transition:width .4s"></div><div id="stProgText" style="position:absolute;top:-18px;right:0;font-size:11px;color:var(--muted)"></div>';
      stCard.parentNode.insertBefore(progBar, stCard);
    }
  }
  function tick(){
    api('/api/speedtest/progress').then(function(r){
      if(r.code === 0 && r.data){
        var s = r.data;
        var pct = s.progress || 0;
        var doneN = s.done||0, totalN = s.total||0, passN = s.passed||0, failN = s.failed||0;
        var fill = $('stProgFill'); var txt = $('stProgText');
        if(fill) fill.style.width = pct + '%';
        if(txt) txt.textContent = pct + '% (' + doneN + '/' + totalN + ')';
        // ★ v1.268 状态条实时刷新（测速中/完成/停止 一眼可见）
        speedTestActive = !!s.running;
        if(s.running){
          stStatus('<span style="color:var(--cyan)">🔵 测速中…</span> 进度 <b>'+pct+'%</b>（已测 <b>'+doneN+'/'+totalN+'</b> · 正常 <b style="color:var(--green)">'+passN+'</b> · 失败 <b style="color:var(--red)">'+failN+'</b>）'+(s.currentName?' · 正在测：'+esc(s.currentName):''));
        }
        // 当前在测的模型高亮
        if(s.currentKey){
          var row = document.getElementById('stRow-' + esc(s.currentKey));
          if(row){
            var cells = row.querySelectorAll('td');
            // ★ v1.262 表结构加两列后，状态列索引 = 5
            var st = cells[5];
            if(st){ st.innerHTML = '<span class="badge amber">测速中…</span>'; }
          }
        }
        // 已完成的渲染结果
        renderSpeedResults(s);
        if(s.running){
          setTimeout(tick, 1200);
        } else {
          speedTestActive = false;
          var wrap = $('stProgWrap');
          if(wrap && wrap.parentNode) wrap.parentNode.removeChild(wrap);
          // ★ v1.268 完成状态条（含最终统计）+ 恢复按钮状态
          if(s.error) stStatus('<span style="color:var(--red)">❌ 测速异常：'+esc(s.error)+'</span>（已测 '+doneN+'/'+totalN+'）');
          else stStatus('<span style="color:var(--green)">✅ 测速完成</span> 共 <b>'+totalN+'</b> 个 · 正常 <b style="color:var(--green)">'+passN+'</b> · 失败 <b style="color:var(--red)">'+failN+'</b>（结果已同步首页排行/模型页/故障转移）');
          if(s.error) toast(s.error, false);
          else toast('测速完成：' + passN + '/' + totalN + ' 正常', true);
          loadSpeedModels();  // 完成后刷新列表（启用状态/测速结果一次性同步）
        }
      }
    });
  }
  tick();
}
// 渲染测速结果到表格行（按 data-key 匹配）
function renderSpeedResults(s){
  var results = s.results || [];
  results.forEach(function(d){
    var key = d.providerId + '::' + d.modelId;
    var row = document.getElementById('stRow-' + esc(key));
    if(!row) return;
    var cells = row.querySelectorAll('td');
    var ok = d.isHealthy;
    // ★ v1.262 表结构已加「启停/模态」两列：索引后移 → 5=上次测速 6=TTFT 7=TPS 8=总耗时
    // ★ v1.276 失败时带上具体原因（地域限制/鉴权失败/限流…），hover 显示完整 msg
    var st = cells[5];
    if(st){
      if(ok){ st.innerHTML = '<span class="badge green">完成</span>'; }
      else {
        var fr = d.failReason || '';
        st.innerHTML = '<span class="badge red" title="'+esc(d.msg||'')+'">'+(fr?'失败·'+esc(fr):'失败')+'</span>';
      }
    }
    if(cells[6]) cells[6].textContent = ok && d.ttftMs > 0 ? d.ttftMs + 'ms' : '—';
    if(cells[7]) cells[7].textContent = ok && d.tps > 0 ? d.tps.toFixed(2) + ' tok/s' : '—';
    if(cells[8]) cells[8].textContent = ok && d.totalMs > 0 ? d.totalMs + 'ms' : '—';
  });
}
// ★ v1.266 一键恢复可用模型：全量测速（自动启用通过 / 不自动停用），修复历史误杀
window.restoreUsableModels = function(){
  if(speedTestActive){ toast('测速进行中，请等待完成或点停止', false); return; }
  if(!confirm('将跑一次全量测速（全部已启用模型），测速通过的自动启用。预计耗时较长（几百模型约30-60分钟），后台运行可离开页面。继续？')) return;
  stStatus('<span style="color:var(--cyan)">🚀 正在启动全量测速…</span>');
  api('/api/speedtest/start', { method:'POST', body:{ autoClose:false, autoEnable:true } }).then(function(r){
    if(r.code === 0){ toast('已启动全量测速，测速通过的模型将自动启用', true); speedTestActive = true; stStatus('<span style="color:var(--cyan)">🔵 测速中…</span>'); pollSpeedProgress(); }
    else { stStatus('<span style="color:var(--red)">❌ 启动失败：'+esc(r.msg||'未知错误')+'</span>'); toast(r.msg||'启动失败', false); }
  });
};
// 启动后台批量测速（前端只发一次，其余交给后端 + 轮询；★v1.230 带两个自动启停开关）
window.runSpeedTest = function(){
  if(speedTestActive){ toast('测速进行中，请等待完成或点停止', false); return; }
  stStatus('<span style="color:var(--cyan)">🚀 正在启动测速…</span>');
  var autoClose = $('stAutoClose') ? $('stAutoClose').checked : false;
  var autoEnable = $('stAutoEnable') ? $('stAutoEnable').checked : true;
  api('/api/speedtest/start', { method:'POST', body: { autoClose: autoClose, autoEnable: autoEnable } }).then(function(r){
    if(r.code === 0){
      speedTestActive = true;
      stStatus('<span style="color:var(--cyan)">🔵 测速中…</span>');
      pollSpeedProgress();
    } else {
      stStatus('<span style="color:var(--red)">❌ 启动失败：'+esc(r.msg||'未知错误')+'</span>');
      toast(r.msg || '启动失败', false);
    }
  });
};
// ===== 聊天（现代双栏：左会话列表 + 右消息区，输入框固定底部，含 qtai-sj） =====
loaders.chat = function(){
 var box = $('view-chat');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 Promise.all([api('/api/conversations'), api('/api/models')]).then(function(res){
  state.conversations = res[0].data || []; state.models = res[1].data || [];
  var convList = (state.conversations||[]).map(function(c){
   var title = c.title||('会话'+c.id);
   var ava = title.charAt(0).toUpperCase();
   return '<div class="chat-conv-item'+(state.currentChatConv===c.id?' active':'')+'" onclick="openConv('+c.id+')">'+
    '<div class="chat-conv-ava">'+esc(ava)+'</div>'+
    '<div class="chat-conv-body">'+
     '<div class="chat-conv-title">'+esc(title)+'</div>'+
     '<div class="chat-conv-time">'+convTime(c.updatedAt||c.createdAt)+'</div>'+
    '</div>'+
    '<div class="chat-conv-ops">'+
     '<button class="btn-ghost btn-sm" title="重命名" onclick="event.stopPropagation();renameConv('+c.id+',\''+esc((c.title||'').replace(/'/g,''))+'\')">✏️</button>'+
     '<button class="btn-ghost btn-sm danger" title="删除" onclick="event.stopPropagation();deleteConv('+c.id+')">🗑</button>'+
    '</div></div>';
  }).join('') || '<div style="color:var(--muted);font-size:12px;padding:14px">暂无会话，点「+ 新」开始</div>';
  var modelOpts = state.models.map(function(m){ return '<option value="'+esc(m.modelId)+'"'+(state.chatModel===m.modelId?' selected':'')+'>'+esc((m.providerLabel? m.providerLabel+' · ':'')+m.displayName)+'</option>'; }).join('');
  if(!modelOpts) modelOpts = '<option value="qtai-sj" selected>🔄 自动化切换</option>';
  box.innerHTML = [
   '<div class="chat-layout" id="chatLayout">',
    '<div class="chat-overlay" id="chatOverlay" onclick="closeChatSide()"></div>',
    '<div class="chat-side" id="chatSide">',
     '<div class="chat-side-head"><b>💬 会话</b><button class="btn-ghost btn-sm" onclick="newChat()" title="新聊天">+ 新</button></div>',
     '<div class="chat-side-list">'+convList+'</div>',
    '</div>',
'<div class="chat-main">'+
     '<div class="chat-toolbar">'+
      '<button class="chat-burger" onclick="toggleChatSide()" title="会话列表">☰</button>'+
      '<span class="chat-toolbar-title" id="chatCurTitle">💬 聊天</span>'+
      '<select id="chatModel" class="input" style="width:170px;border-radius:16px;padding:6px 10px">'+modelOpts+'</select>'+
      '<button class="chat-toggle" id="thinkBtn" onclick="toggleThink()" title="开启后模型进行深度推理（思考型模型生效）">🧠 深度思考</button>'+
      '<button class="btn-ghost btn-sm" onclick="compactChat()" title="压缩上下文：保留最近N条，更早折叠成摘要（长对话省Token）">🧹 压缩</button>'+
      '<button class="btn-ghost btn-sm" onclick="deleteConv()" title="删除当前会话">🗑</button>'+
     '</div>'+
     '<div id="chatMsgs" class="chat-msgs"><div class="msg-row system"><div class="bubble">👋 点 ☰ 打开会话列表，输入框固定在底部，📎可发图片/文件</div></div></div>',
     '<div class="chat-input"><div style="display:flex;flex-direction:column;flex:1;min-width:0"><div class="chat-attach-preview" id="chatAttachPreview"></div><div style="display:flex;gap:8px;align-items:center"><button class="chat-att" onclick="pickChatFile()" title="上传图片/文件">📎</button><input id="chatInput" class="input" placeholder="输入消息... (Enter发送)" onkeydown="if(event.key===\'Enter\')sendChat()"></div></div><button class="btn" onclick="sendChat()">发送</button></div>',
    '</div>',
   '</div>'
  ].join('');
  if(state.conversations.length && !state.currentChatConv){
   state.currentChatConv = state.conversations[0].id;
   loadConvMsgs();
  }
 });
};
function convTime(ts){
 if(!ts) return '';
 var d = new Date(ts); var now = new Date();
 if(d.toDateString()===now.toDateString()) return d.getHours()+':'+String(d.getMinutes()).padStart(2,'0');
 return (d.getMonth()+1)+'/'+d.getDate();
}
function fmtTime2(ts){
 if(!ts) return '';
 var d = new Date(ts);
 return d.getHours()+':'+String(d.getMinutes()).padStart(2,'0');
}
window.toggleChatSide = function(){
 var s = $('chatSide'); var o = $('chatOverlay');
 if(!s) return;
 var open = s.classList.toggle('open');
 if(o) o.classList.toggle('show', open);
};
window.closeChatSide = function(){
 var s = $('chatSide'); var o = $('chatOverlay');
 if(s) s.classList.remove('open');
 if(o) o.classList.remove('show');
};
window.openConv = function(id){
 state.currentChatConv = id;
 document.querySelectorAll('.chat-conv-item').forEach(function(x){ x.classList.remove('active'); });
 var el2 = document.querySelector('.chat-conv-item[onclick="openConv('+id+')"]');
 if(el2) el2.classList.add('active');
 // 更新顶部标题
 var title = '💬 聊天';
 (state.conversations||[]).forEach(function(c){ if(c.id===id) title = c.title || ('会话'+c.id); });
 var tt = $('chatCurTitle'); if(tt) tt.textContent = title;
 closeChatSide();
 loadConvMsgs();
};

// ★ v1.121 结构化流水渲染：思考/工具/结果/答案折叠卡片（智能折叠式）
window._renderBlocks = function(blocks){
  if(!blocks || !blocks.length) return '';
  var out = '';
  for(var i=0;i<blocks.length;i++){
    var b = blocks[i];
    if(!b) continue;
    if(b.kind === 'text'){
      out += b.content ? renderMd(b.content) : '';
    } else if(b.kind === 'group'){
      var kids = b.children||[];
      var toolN = 0, thinkN = 0, searchN = 0;
      for(var k=0;k<kids.length;k++){
        var kt = kids[k].tagName||'';
        if(kt==='tool') toolN++;
        if(kt==='think'||kt==='thinking') thinkN++;
        if(kt==='search') searchN++;
      }
      var gtitle = '';
      if(b.groupType==='search_only') gtitle = '🔍 搜索 ('+searchN+')';
      else if(b.groupType==='tools_only') gtitle = '🔧 工具调用 ('+toolN+')';
      else gtitle = '💭 思考'+(toolN>0?' · 🔧 工具 ('+toolN+')':'');
      out += '<section class="structured-group">'
        + '<div class="sg-row" onclick="this.parentNode.classList.toggle(\'open\')"><span class="sg-caret">▸</span><span class="sg-title">'+gtitle+'</span><span class="sg-caret2">展开/收起</span></div>'
        + '<div class="sg-body">'+window._renderBlocks(kids)+'</div></section>';
    } else {
      var tag = b.tagName||'';
      var content = b.content||'';
      if(tag==='think'||tag==='thinking'){
        out += '<section class="structured-think">'
          + '<div class="st-row" onclick="this.parentNode.parentNode.classList.toggle(\'open\')"><span class="sg-caret">▸</span><span class="sg-title">💭 思考过程</span><span class="sg-caret2">'+(b.closed===false?'⏳':'展开/收起')+'</span></div>'
          + '<div class="st-body">'+renderMd(content)+'</div></section>';
      } else if(tag==='tool'){
        var tname = (b.attrs && b.attrs.name) ? b.attrs.name : '工具';
        out += '<section class="structured-tool">'
          + '<div class="st-tool-row" onclick="this.parentNode.parentNode.classList.toggle(\'open\')"><span class="tool-ic">🔧</span><span class="tool-name">'+esc(tname)+'</span><span class="sg-caret2">调用参数</span></div>'
          + '<div class="st-tool-body"><pre>'+esc(content)+'</pre></div></section>';
      } else if(tag==='tool_result'){
        var tname2 = (b.attrs && b.attrs.name) ? b.attrs.name : '';
        out += '<section class="structured-tool-result">'
          + '<div class="st-tool-row" onclick="this.parentNode.parentNode.classList.toggle(\'open\')"><span class="tool-ic">📦</span><span class="tool-name">'+(b.attrs && b.attrs.status ? '结果 '+esc(b.attrs.status) : '结果')+'</span><span class="sg-caret2">'+(b.attrs && b.attrs.name ? esc(tname2) : '展开/收起')+'</span></div>'
          + '<div class="st-body">'+renderMd(content)+'</div></section>';
      } else if(tag==='search'){
        out += '<section class="structured-tool">'
          + '<div class="st-tool-row"><span class="tool-ic">🔍</span><span class="tool-name">搜索</span></div>'
          + '<div class="st-body">'+renderMd(content)+'</div></section>';
      } else if(tag==='details'||tag==='detail'){
        out += '<details class="structured-details"><summary>'+(b.attrs && b.attrs.title ? esc(b.attrs.title) : '详情')+'</summary>'+renderMd(content)+'</details>';
      } else {
        // 未知标签：渲染原始 XML（保留信息）
        out += b.xml ? renderMd(b.xml) : '';
      }
    }
  }
  return out;
};
window._msgCopyStore = [];
window.copyChatMsg = function(i){
  var c = window._msgCopyStore[i];
  if(c == null){ toast('内容为空', false); return; }
  copyText(c, '已复制');
};
window.unescapeHtml = function(str){
  var d = document.createElement('div');
  d.innerHTML = str;
  return d.textContent || d.innerText || '';
};
window._renderMsgContent = function(m){
  if(m && m.content_blocks && m.content_blocks.length) return window._renderBlocks(m.content_blocks);
  return renderMd((m && m.content) || '');
};
window.loadConvMsgs = function(){
 api('/api/conversations/'+(state.currentChatConv||0)).then(function(r){
  if(r.code === 0){
   var msgs = r.data.messages || [];
   $('chatMsgs').innerHTML = msgs.map(function(m){
    var t = fmtTime2(m.createdAt);
    // ★ v86 树形分支：用户消息带 ✏️编辑（改后可重新生成）、助手消息带 🔄重生成
    var ops = m.role==='user'
     ? '<span style="opacity:.7;font-size:11px;margin-left:6px"><button class="btn-ghost btn-sm" style="padding:0 6px" onclick="editMsg('+m.id+')" title="编辑这条消息">✏️</button></span>'
     : (m.role==='assistant' ? '<span style="opacity:.7;font-size:11px;margin-left:6px"><button class="btn-ghost btn-sm" style="padding:0 6px" onclick="regenFrom(this)" data-mid="'+m.id+'" title="在此重新生成（分叉）">🔄</button></span>' : '');
    if(m.role==='user') return '<div class="msg-row user"><div class="bubble">'+window._renderMsgContent(m)+ops+'<div class="msg-time">'+t+'</div></div></div>';
    var ci = -1;
    if(m.content){
     ci = window._msgCopyStore.length;
     window._msgCopyStore.push(m.content);
    }
    var copyBtn = (ci >= 0 ? '<span style="opacity:.7;font-size:11px;margin-left:6px"><button class="btn-ghost btn-sm" style="padding:0 6px" onclick="copyChatMsg('+ci+')" title="复制这条回复">📋</button></span>' : '');
    return '<div class="msg-row assistant"><div class="chat-ava">🤖</div><div class="bubble chat-msg-structured">'+window._renderMsgContent(m)+ops+copyBtn+'<div class="msg-time">'+t+'</div></div></div>';
   }).join('') || '<div class="msg-row system"><div class="bubble">空对话</div></div>';
   var e3 = $('chatMsgs'); if(e3) e3.scrollTop = e3.scrollHeight;
  }
 });
};
// ★ v86 编辑历史消息（改内容→其后删除→重新生成）
window.editMsg = function(mid){
 var msgs = window._chatMsgsCache || [];
 var found = null;
 api('/api/conversations/'+(state.currentChatConv||0)).then(function(r){
  msgs = (r&&r.data&&r.data.messages)||[];
  window._chatMsgsCache = msgs;
  msgs.forEach(function(m){ if(m.id===mid) found = m; });
  if(!found){ toast('消息不存在',false); return; }
  prompt('编辑这条消息（编辑后将重新生成）：', found.content || '');
 });
};
// 用 openModal 编辑（更稳）
window.editMsg = function(mid){
 var msgs = (window._chatMsgsCache)||[];
 var found = null;
 msgs.forEach(function(m){ if(m.id===mid) found = m; });
 if(!found){
  api('/api/conversations/'+(state.currentChatConv||0)).then(function(r){
   window._chatMsgsCache = (r&&r.data&&r.data.messages)||[];
   editMsg(mid);
  });
  return;
 }
 openModal('✏️ 编辑消息', '<div class="form-row"><label>新内容（保存后此条之后的回复会重新生成）</label><textarea id="editMsgContent" class="input" rows="5">'+esc(found.content||'')+'</textarea></div>', function(){
  var nc = ($('editMsgContent')||{}).value ? $('editMsgContent').value.trim() : '';
  if(!nc){ toast('内容不能为空',false); return; }
  api('/api/conversations/'+(state.currentChatConv||0)+'/messages/'+mid, { method:'PUT', body:{ content: nc } }).then(function(rr){
   toast(rr.msg || '已编辑', rr.code===0);
   if(rr.code===0){ closeModal(); loadConvMsgs(); }
  });
 });
};
// ★ v86 重新生成（从该助手消息之前截断，发一条 continuation 触发分叉重生成）
window.regenFrom = function(btn){
 var mid = (btn&&btn.getAttribute && btn.getAttribute('data-mid')) || 0;
 if(!mid){ toast('无法定位消息',false); return; }
 if(!confirm('👉 从这条消息重新生成？此后的回复将被替换（树形分叉）')) return;
 var msgs = window._chatMsgsCache || [];
 api('/api/conversations/'+(state.currentChatConv||0)).then(function(r){
  window._chatMsgsCache = (r&&r.data&&r.data.messages)||[];
  msgs = window._chatMsgsCache;
  // 找到该助手消息对应的上一条用户消息作为重生成基点
  var idx = -1; msgs.forEach(function(m,i){ if(m.id===mid) idx=i; });
  if(idx<0){ toast('消息未找到',false); return; }
  // 找该条之前的最近 user 消息（重生成基点）
  var base = 0;
  for(var i=idx-1;i>=0;i--){ if(msgs[i].role==='user'){ base = msgs[i].id; break; } }
  if(!base){ toast('没有可重生的基点',false); return; }
  // 用基点之后的 user 内容重发（重建上下文，走 truncate + regenFrom）
  var userContent = '';
  for(var i=idx-1;i>=0;i--){ if(msgs[i].role==='user'){ userContent = msgs[i].content; break; } }
  sendChatWithRegen(base, userContent);
 });
};
// 重生成：先截断再发（复用 sendChat 逻辑，但带 regenFrom）
window.sendChatWithRegen = function(baseId, content){
 setTimeout(function(){
  api('/api/chat', { method:'POST', body: { conversationId: state.currentChatConv||0, content: content, model: $('chatModel').value||'qtai-sj', thinking: window._thinkOn(), regenFrom: baseId } }).then(function(r){
   if(r.code===0){ toast('已重新生成',true); loadConvMsgs(); } else toast(r.msg||'重生成失败',false);
  });
 }, 300);
};
// ★ v86 压缩上下文（Context Compact：保留最近 12 条，更早折叠成摘要）
window.compactChat = function(){
 var convId = state.currentChatConv || 0;
 if(!convId){ toast('请先打开会话',false); return; }
 if(!confirm('🧹 压缩当前对话上下文？保留最近 12 条，更早内容折叠成摘要（长对话省 Token，可随时继续）')) return;
 api('/api/conversations/'+convId+'/compact', { method:'POST', body:{ keepLast: 12 } }).then(function(r){
  toast(r.msg || '已压缩', true);
  if(r.code===0) loadConvMsgs();
 });
};
// ===== 深度思考开关（开启后请求带 thinking，思考型模型生效） =====
window._thinkOn = function(){ try{ return localStorage.getItem('qt_think')==='1'; }catch(e){ return false; } };
window.toggleThink = function(){
 var on = !window._thinkOn();
 try{ localStorage.setItem('qt_think', on?'1':'0'); }catch(e){}
 var tb = $('thinkBtn'); if(tb) tb.classList.toggle('on', on);
 toast(on ? '🧠 深度思考已开启' : '深度思考已关闭', true);
};
// 轻量 Markdown 渲染：转义 HTML -> 代码壳(复制/下载) -> think剥离 -> 图片 -> 换行
window._codeStore = window._codeStore || [];
var CODE_EXT = {js:'.js',javascript:'.js',ts:'.ts',typescript:'.ts',python:'.py',py:'.py',bash:'.sh',sh:'.sh',shell:'.sh',html:'.html',css:'.css',json:'.json',java:'.java',kotlin:'.kt',kt:'.kt',sql:'.sql',go:'.go',rust:'.rs',rs:'.rs',c:'.c',cpp:'.cpp',yaml:'.yml',yml:'.yml',md:'.md',markdown:'.md',xml:'.xml',dockerfile:'.Dockerfile'};
// ★ v1.122 增强版 Markdown 渲染：代码壳/加粗/斜体/标题/列表/表格/引用/链接/任务清单/图片/换行
function renderMd(t){
 var codes = [];
 var s = String(t||'');
 // 0) 先抽离代码块（避免 esc 破坏）
 s = s.replace(/```([\w+#.-]*)[^\S\n]*\n?([\s\S]*?)```/g, function(m, lang, code){
  codes.push({lang:(lang||'text').toLowerCase(), code:code.replace(/\n+$/,'')});
  return '\u0000C' + (codes.length-1) + '\u0000';
 });
 s = esc(s);
 // 保险：剥离残余 think 标签
 s = s.replace(/&lt;think&gt;[\s\S]*?(&lt;\/think&gt;|$)/g, '');
 // 表格（整段提取：| a | b | 型表格）
 s = s.replace(/((?:\|[^\n]*\|\s*\n)+)/g, function(m){
  var lines = m.trim().split(/\n/).map(function(l){ return l.trim(); });
  if(lines.length < 2) return m;
  // 第二行是分隔线 --- 才算表格
  var sep = lines[1] || '';
  if(!/^\|?[\s:|-]+\|?$/.test(sep) || sep.indexOf('-') < 0) return m;
  var html = '<div class="md-table"><table>';
  lines.forEach(function(line, idx){
   if(idx === 1) return; // 跳过分隔线
   var cells = line.replace(/^\||\|$/g,'').split('|').map(function(c){ return c.trim(); });
   var tag = idx === 0 ? 'th' : 'td';
   html += '<tr>' + cells.map(function(c){
    c = c.replace(/\*\*([^*\n]+)\*\*/g, '<b>$1</b>');
    c = c.replace(/`([^`\n]+)`/g, '<code class="ic">$1</code>');
    c = c.replace(/\[(.*?)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank">$1</a>');
    return '<'+tag+'>'+c+'</'+tag+'>';
   }).join('') + '</tr>';
  });
  return html + '</table></div>';
 });
 // 任务清单 - [x] / - [ ]（必须在 ul/ol 之前处理，否则被列表吞掉）
 s = s.replace(/^[\s]*[-*]\s*\[([ xX])\]\s+(.+)$/gm, function(m, done, txt){
  var checked = (done === 'x' || done === 'X') ? 'checked' : '';
  return '<div class="md-task"><input type="checkbox" disabled ' + checked + '> <span>' + txt + '</span></div>';
 });
 // 标题 # ~ ######
 s = s.replace(/^#{1,6}\s+(.+)$/gm, function(m, txt){
  var n = (m.match(/^#+/) || [''])[0].length;
  return '<h' + n + ' class="md-h">' + txt + '</h' + n + '>';
 });
 // 引用块 > xxx
 s = s.replace(/^&gt;\s?(.+)$/gm, '<blockquote class="md-quote">$1</blockquote>');
 // 无序列表 - / * / + （多行合并成 ul）
 s = s.replace(/((?:^[\s]*[-*+]\s+.+\n?)+)/gm, function(m){
  var items = m.split(/\n/).map(function(l){ return l.replace(/^[\s]*[-*+]\s+/, ''); }).filter(Boolean);
  return '<ul class="md-ul">' + items.map(function(it){
   it = it.replace(/\*\*([^*\n]+)\*\*/g, '<b>$1</b>');
   it = it.replace(/`([^`\n]+)`/g, '<code class="ic">$1</code>');
   it = it.replace(/\[(.*?)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank">$1</a>');
   return '<li>' + it + '</li>';
  }).join('') + '</ul>';
 });
 // 有序列表 1. 2. 3.
 s = s.replace(/((?:^[\s]*\d+\.\s+.+\n?)+)/gm, function(m){
  var items = m.split(/\n/).map(function(l){ return l.replace(/^[\s]*\d+\.\s+/, ''); }).filter(Boolean);
  return '<ol class="md-ol">' + items.map(function(it){
   it = it.replace(/\*\*([^*\n]+)\*\*/g, '<b>$1</b>');
   it = it.replace(/`([^`\n]+)`/g, '<code class="ic">$1</code>');
   return '<li>' + it + '</li>';
  }).join('') + '</ol>';
 });
 // 行内 `code`
 s = s.replace(/`([^`\n]+)`/g, '<code class="ic">$1</code>');
 // 链接 [text](url)
 s = s.replace(/\[([^\[\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
 // 图片 URL（png/jpg/gif/webp/svg）
 s = s.replace(/(https?:\/\/[^\s<>\)]+\.(png|jpe?g|gif|webp|svg))/gi, '<img src="$1" alt="img" style="max-width:100%;border-radius:6px">');
 // /uploads/ 本地图片
 s = s.replace(/(\/uploads\/[^\s<>\)]+)/g, '<img src="$1" alt="img" style="max-width:100%;border-radius:6px">');
 // 加粗
 s = s.replace(/\*\*([^*\n]+)\*\*/g, '<b>$1</b>');
 // 斜体
 s = s.replace(/(?<![*\w])\*([^*\n]+)\*(?![*\w])/g, '<i>$1</i>');
 // 换行
 s = s.replace(/\n/g, '<br>');
 // 还原代码壳
 s = s.replace(/\u0000C(\d+)\u0000/g, function(m, i){
  var c = codes[+i]; if(!c) return '';
  window._codeStore.push({code:c.code, ext:CODE_EXT[c.lang]||'.txt'});
  var si = window._codeStore.length - 1;
  return '<div class="code-shell"><div class="code-head"><span class="code-lang">'+esc(c.lang)+'</span>'+
   '<span class="code-ops"><button class="code-btn" onclick="copyCodeBlock('+si+',this)">复制</button>'+
   '<button class="code-btn" onclick="downloadCodeBlock('+si+')">下载</button></span></div>'+
   '<pre><code>'+esc(c.code)+'</code></pre></div>';
 });
 return s;
}
window.copyCodeBlock = function(i, btn){
 var c = window._codeStore[i]; if(!c) return;
 copyText(c.code);
 if(btn){ btn.textContent = '已复制'; setTimeout(function(){ btn.textContent = '复制'; }, 1200); }
};
window.downloadCodeBlock = function(i){
 var c = window._codeStore[i]; if(!c) return;
 var blob = new Blob([c.code], {type:'text/plain;charset=utf-8'});
 var a = document.createElement('a');
 a.href = URL.createObjectURL(blob);
 a.download = 'snippet-' + Date.now() + c.ext;
 document.body.appendChild(a); a.click();
 setTimeout(function(){ URL.revokeObjectURL(a.href); a.remove(); }, 500);
};
// 待发送附件
state.chatAttachments = state.chatAttachments || [];
window.pickChatFile = function(){
 var inp = document.createElement('input');
 inp.type='file'; inp.accept='image/*,.pdf,.txt,.md,.json,.csv,.doc,.docx,.zip,.mp4';
 inp.onchange = function(){
  var f = inp.files[0]; if(!f) return;
  var reader = new FileReader();
  reader.onload = function(){
   api('/api/upload',{method:'POST',body:{filename:f.name,mime:f.type,data:reader.result}}).then(function(r){
    if(r.code===0){ state.chatAttachments.push({url:r.data.url,name:r.data.name,mime:r.data.mime}); toast('已附加 '+r.data.name, true); renderAttachPreview(); }
    else toast(r.msg||'上传失败', false);
   });
  };
  reader.readAsDataURL(f);
 };
 inp.click();
};
function renderAttachPreview(){
 var box = $('chatAttachPreview'); if(!box) return;
 box.innerHTML = (state.chatAttachments||[]).map(function(a,i){
  var isImg = (a.mime||'').indexOf('image')===0 || /\.(png|jpe?g|gif|webp)$/i.test(a.name);
  return '<span class="att-chip" onclick="removeAttach('+i+')" title="点击移除">'+(isImg?'🖼':'📎')+' '+esc(a.name)+' ✕</span>';
 }).join('');
}
window.removeAttach = function(i){ state.chatAttachments.splice(i,1); renderAttachPreview(); };
window.sendChat = function(){
 var input = $('chatInput'); if(!input) return;
 var content = input.value.trim();
 var atts = state.chatAttachments||[];
 if(!content && !atts.length) return;
 if(window._chatBusy) return;
 window._chatBusy = true;
 var convId = state.currentChatConv || 0;
 var model = $('chatModel').value || 'qtai-sj';
 state.chatModel = model;
 var msgs = $('chatMsgs');
 // 组装发送文本：附件作为引用附在末尾
 var sendText = content;
 if(atts.length){
  sendText += (content?'\n\n':'') + atts.map(function(a){ return '[附件:'+a.name+']('+a.url+')'; }).join('\n');
 }
 // 构建用户消息（局部 DOM，不用 innerHTML 拼接全局）
 var uRow = document.createElement('div'); uRow.className = 'msg-row user';
 uRow.innerHTML = '<div class="bubble">'+renderMd(content)+
   (atts.length?'<div class="chat-attach-preview">'+atts.map(function(a){return '<span class="att-chip">📎 '+esc(a.name)+'</span>';}).join('')+'</div>':'')+
   '<div class="msg-time">'+fmtTime2(Date.now())+'</div></div>';
 msgs.appendChild(uRow);
 // 构建助手占位（局部引用，不用全局 id，避免重复 id 导致覆盖上一条）
 var aRow = document.createElement('div'); aRow.className = 'msg-row assistant';
 aRow.innerHTML = '<div class="chat-ava">🤖</div><div class="assistant-col"></div>';
 msgs.appendChild(aRow);
 var col = aRow.querySelector('.assistant-col');
 msgs.scrollTop = msgs.scrollHeight;
 input.value = ''; state.chatAttachments=[]; renderAttachPreview();
// ★ v1.127 SSE 流式：直接调网关 /v1/chat/completions stream=true，逐字渲染
  col.innerHTML = '<div class="bubble chat-wait-bubble">⏳ 思考中…</div><div class="msg-time">'+fmtTime2(Date.now())+'</div>';
  msgs.scrollTop = msgs.scrollHeight;
  var wb = col.querySelector('.chat-wait-bubble');
  var fullText = '';
  var reasoningText = '';
  var renderTimer = null;
  function scheduleRender(){
   if(renderTimer) return;
   renderTimer = setTimeout(function(){
    renderTimer = null;
    var html = '';
    if(reasoningText && !fullText){
     html += '<div class="chat-reason" onclick="this.classList.toggle(\'open\')">💭 思考过程（点击展开）<div class="cr-body">'+esc(reasoningText)+'</div></div>';
    }
    html += '<div class="bubble">'+renderMd(fullText)+(fullText?'':'▍')+'</div><div class="msg-time">'+fmtTime2(Date.now())+'</div>';
    col.innerHTML = html;
    msgs.scrollTop = msgs.scrollHeight;
    wb = col.querySelector('.chat-wait-bubble');
   }, 60);
  }
  // ★ v1.128b SSE 流式：改走后台代理 /api/chat/stream（qt_token 鉴权 → 回环转发网关 → SSE 透传），修复 v1.127 直调网关 401
  fetch('/api/chat/stream', {
   method: 'POST',
   headers: { 'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token },
   body: JSON.stringify({ model: model, messages: [{ role: 'user', content: sendText }], stream: true, thinking: window._thinkOn(), conversationId: convId })
  }).then(function(res){
   if(!res.ok || !res.body){
    col.innerHTML = '<div class="bubble">⚠️ 流式请求失败（'+(res.status||'')+'）</div>';
    window._chatBusy = false; return;
   }
   var reader = res.body.getReader();
   var decoder = new TextDecoder();
   var buffer = '';
   function pump(){
    return reader.read().then(function(r){
     if(r.done){ finish(); return; }
     buffer += decoder.decode(r.value, { stream: true });
     var parts = buffer.split('\n\n');
     buffer = parts.pop();
     parts.forEach(function(p){
      var line = p.trim();
      if(!line.startsWith('data:')) return;
      var data = line.slice(5).trim();
      if(data === '[DONE]'){ finish(); return; }
      try{
       var obj = JSON.parse(data);
       var delta = (obj.choices && obj.choices[0] && obj.choices[0].delta) || {};
       var c = delta.content || '';
       var rsn = delta.reasoning_content || delta.reasoning || '';
       if(rsn) reasoningText += rsn;
       if(c){ fullText += c; scheduleRender(); }
      }catch(e){}
     });
     return pump();
    });
   }
   function finish(){
    if(fullText){
     col.innerHTML = window._renderMsgContent({ content: fullText, content_blocks: null }) + '<div class="msg-time">'+fmtTime2(Date.now())+'</div>';
     msgs.scrollTop = msgs.scrollHeight;
    }
    window._chatBusy = false;
    if(convId === 0){
     api('/api/chat', { method:'POST', body: { conversationId: 0, content: sendText, model: model, thinking: window._thinkOn() } }).then(function(r){
      if(r.code === 0 && r.data && r.data.conversationId){ state.currentChatConv = r.data.conversationId; loaders.chat(); }
     });
    }
   }
   return pump();
  }).catch(function(err){
   col.innerHTML = '<div class="bubble">⚠️ 流式请求异常：'+esc(err.message)+'</div>';
   window._chatBusy = false;
  });
};
window.newChat = function(){
 state.currentChatConv = 0;
 closeChatSide();
 var msgs = $('chatMsgs'); if(msgs) msgs.innerHTML = '<div class="msg-row system"><div class="bubble">新对话，开始输入吧</div></div>';
 var tt = $('chatCurTitle'); if(tt) tt.textContent = '💬 新聊天';
 var inp = $('chatInput'); if(inp) inp.focus();
 toast('已开始新聊天', true);
};
window.renameConv = function(id, oldTitle){
 openModal('重命名会话', '<div class="form-row"><label>输入自定义标题（或让 AI 生成后自行修改）</label><input class="input" id="renameInput" value="'+esc(oldTitle||'')+'"></div>'+
  '<div class="form-row" style="font-size:12px;color:var(--muted)">💡 新对话已自动用首条消息生成标题，这里可自由修改</div>', function(){
  var t = $('renameInput').value.trim();
  if(!t){ toast('标题不能为空',false); return; }
  api('/api/conversations/'+id+'/rename',{method:'POST',body:{title:t}}).then(function(r){
   if(r.code===0){ toast('标题已更新',true); closeModal(); api('/api/conversations').then(function(rr){ state.conversations=(rr&&rr.data)||[]; loaders.chat(); }); } else toast(r.msg,false);
  });
 });
};
window.deleteConv = function(id){
 var cid = id || state.currentChatConv;
 if(!cid){ toast('请先选择会话', false); return; }
 if(!confirm('删除该会话？')) return;
 api('/api/conversations/' + cid, { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); state.currentChatConv = 0; loaders.chat(); } else toast(r.msg, false);
 });
};
"""
}