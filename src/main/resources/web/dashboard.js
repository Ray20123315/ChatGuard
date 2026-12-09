"use strict";
const $ = id => document.getElementById(id);
const views = {
  overview:["總覽","營運總覽","OPERATIONS OVERVIEW","追蹤今日聊天審查、案件與伺服器安全狀態。"],
  cases:["審查案件","案件管理","MODERATION CASES","查詢待複核案件與近期歷史紀錄。"],
  security:["安全事件","安全事件","SECURITY EVENTS","檢視異常活動、確認事件與相關證據。"],
  network:["跨服狀態","跨服狀態","NETWORK STATUS","查看快照產生時仍在租約內的後端；此清單不是 realm 授權範圍。"],
  api:["API 使用量","API 使用量","MODEL USAGE","追蹤今日模型請求、錯誤與預估費用。"]
};
const categories = {POLITICS:"現實政治",SEXUAL:"色情／性騷擾",INSULT:"侮辱",PROVOCATION:"挑釁",FLAMEBAIT:"引戰",DISCRIMINATION:"歧視",THREAT:"威脅",DOXXING:"公開個資",SPAM:"洗頻／廣告",UNKNOWN:"未確認"};
const kinds = {REPORT:"玩家檢舉",APPEAL:"申訴",VIOLATION:"違規",HOLD:"暫停發送"};
const states = {PENDING:"待複核",ACTIVE:"生效中",HELD:"暫停發送",UPHELD:"維持原判",REVOKED:"已撤銷",OPEN:"待確認",CONFIRMED:"已確認"};
const eventTypes = {ILLEGAL_ITEM_CREATION:"非法物品製造",LAG_MACHINE_CREATION:"製造卡服機",ILLEGAL_ITEM_REMOVED:"非法物品清理",COMMAND_RATE:"指令頻率異常",BLOCK_ACTION_RATE:"方塊操作異常",BLOCK_BREAK_RATE:"破壞頻率異常",REDSTONE_RATE:"紅石活動異常",NEIGHBOR_UPDATE_RATE:"鄰居更新異常",ENTITY_SPAWN_RATE:"實體生成異常",EXPLOSION_RATE:"爆炸規模異常",EXPLOSION:"爆炸事件",SECURITY_CAPACITY:"追蹤容量限制",VERIFIED_SECURITY_ABUSE:"已確認安全事件",CHUNK_REPAIR_REQUEST:"區塊復原請求"};
const number = new Intl.NumberFormat("zh-TW");
const date = new Intl.DateTimeFormat("zh-TW",{timeZone:"Asia/Taipei",year:"numeric",month:"2-digit",day:"2-digit"});
const clock = new Intl.DateTimeFormat("zh-TW",{timeZone:"Asia/Taipei",hour:"2-digit",minute:"2-digit",second:"2-digit",hourCycle:"h23"});
const fmt = n => Number.isFinite(n)?number.format(n):"—";
const money = n => n>0&&n<.0001?"< $0.0001":"$"+n.toFixed(n>0&&n<.01?4:2);
const validTime = n => Number.isSafeInteger(n)&&n>=0&&n<=8640000000000000;
const when = n => validTime(n)?date.format(n)+" "+clock.format(n):"—";
const nameOf = (map,key) => Object.hasOwn(map,key)?map[key]:String(key??"—");
const text = (v) => v==null||v===""?"—":String(v);
let token="", data=null, sequence=0, controller=null, timer=null, current="overview", scope="pending", busy=false;
function element(tag,cls,value){const node=document.createElement(tag);if(cls)node.className=cls;if(value!==undefined)node.textContent=value;return node}
function icon(name){const svg=document.createElementNS("http://www.w3.org/2000/svg","svg");svg.setAttribute("aria-hidden","true");const use=document.createElementNS("http://www.w3.org/2000/svg","use");use.setAttribute("href","#i-"+name);svg.append(use);return svg}
function status(value){return element("span","status-pill "+(["PENDING","OPEN","HELD"].includes(value)?"warn":value==="CONFIRMED"||value==="ACTIVE"?"bad":["UPHELD","REVOKED"].includes(value)?"good":""),nameOf(states,value))}
function empty(title,description){const el=element("div","empty");el.append(icon("file"),element("strong","",title),element("small","",description));return el}
function button(label,fn,cls="text-button"){const b=element("button",cls,label);b.type="button";b.addEventListener("click",fn);return b}
function metric(label,value,hint,iconName,tone="cyan"){const card=element("article","metric"), top=element("div","metric-top"),ico=element("div","metric-icon "+tone);ico.append(icon(iconName));top.append(element("span","",label),ico);card.append(top,element("strong","",value),element("small","",hint));return card}
function setView(view){if(!views[view]||!token)return;current=view;for(const k of Object.keys(views))$("view-"+k).hidden=k!==view;document.querySelectorAll("#nav [data-view]").forEach(b=>{const active=b.dataset.view===view;b.classList.toggle("active",active);if(active)b.setAttribute("aria-current","page");else b.removeAttribute("aria-current")});const [crumb,title,label,desc]=views[view];$("crumb").textContent=crumb;$("page-title").textContent=title;$("section-label").textContent=label;$("page-description").textContent=desc;if(data){if(view==="cases")renderCases();if(view==="security")renderIncidents()}window.scrollTo(0,0)}
function connection(stale,message){$("connection").classList.toggle("stale",stale);$("connection-text").textContent=message}
function renderDistribution(stats){const total=Math.max(0,stats.messages),blocked=Math.max(0,stats.blocked),uncertain=Math.max(0,stats.uncertain);const rows=[["規則命中",blocked,"hit"],["未確認／服務不可用",uncertain,"uncertain"],["其餘已記錄訊息",Math.max(0,total-blocked-uncertain),"other"]];const target=$("distribution");target.replaceChildren();for(const [label,count,cls] of rows){const row=element("div","dist-row "+cls),l=element("span","dist-label"),v=element("strong","",fmt(count));l.append(element("span","dot"),element("span","",label));v.append(element("small","",total?(count/total*100).toFixed(1)+"%":"—"));const progress=element("progress");progress.max=Math.max(total,count,1);progress.value=count;progress.setAttribute("aria-label",label);row.append(l,v,progress);target.append(row)}}
function nodes(){const entries=data.network.readyNodes;const atLeast=data.network.truncated===true;const small=$("nodes-small"),list=$("node-list");small.replaceChildren();list.replaceChildren();$("network-summary").textContent=entries.length?(atLeast?"至少 ":"")+fmt(entries.length)+" 個節點在快照時心跳有效"+(atLeast?"；僅顯示前 "+fmt(entries.length)+" 個":""):"這份快照沒有有效節點心跳";$("network-limit").textContent=atLeast?"僅顯示前 "+fmt(entries.length)+" 個節點，總數未知。":"此清單顯示快照內的有效心跳。";for(const n of entries.slice(0,8)){const p=element("span","node-pill");p.append(element("span","dot"),element("span","",n));small.append(p)}if(entries.length>8)small.append(element("span","node-pill","+"+(entries.length-8)));for(const n of entries){const c=element("div","node-card"),t=element("div");t.append(element("strong","",n),element("small","","快照時心跳有效"));c.append(icon("network"),t);list.append(c)}if(!entries.length)list.append(empty("沒有已登記節點","獨立模式、後端未啟動或尚未登記。"))}
function activity(target,rows,isCase){target.replaceChildren();if(!rows.length){target.append(empty(isCase?"目前沒有待複核案件":"目前沒有安全事件","尚無符合條件的紀錄。"));return}for(const r of rows.slice(0,5)){const b=button("",()=>details(r,isCase),"activity-row"),ic=element("span","activity-icon"),copy=element("span","activity-copy");ic.append(icon(isCase?"file":"shield"));copy.append(element("strong","",isCase?"#"+r.id+" · "+nameOf(kinds,r.kind)+" · "+nameOf(categories,r.category):"#"+r.id+" · "+nameOf(eventTypes,r.type)),element("small","",when(r.at)+(isCase?" · "+text(r.text):" · "+text(r.location))));b.append(ic,copy,status(r.state));target.append(b)}}
function table(target,rows,columns,isCase){target.replaceChildren();if(!rows.length){target.append(empty("沒有符合條件的紀錄","調整篩選條件，或等待新紀錄。"));return}const t=element("table");t.setAttribute("role","table");const thead=t.createTHead();thead.setAttribute("role","rowgroup");const head=thead.insertRow();head.setAttribute("role","row");for(const col of columns){const th=element("th","",col[0]);th.scope="col";th.setAttribute("role","columnheader");head.append(th)}const body=t.createTBody();body.setAttribute("role","rowgroup");for(const r of rows){const tr=body.insertRow();tr.setAttribute("role","row");for(const [label,render] of columns){const cell=tr.insertCell(),v=render(r);cell.dataset.label=label;cell.setAttribute("role","cell");if(v instanceof Node)cell.append(v);else cell.textContent=String(v??"—")}}target.append(t)}
function clip(value){const e=element("span","clip",text(value));e.title=text(value);return e}
function matches(r,query,fields){return !query||fields.some(key=>String(r[key]??"").toLocaleLowerCase().includes(query))}
function renderCases(){const raw=scope==="pending"?data.cases:data.history,q=$("case-search").value.trim().toLocaleLowerCase(),kind=$("case-kind").value;const rows=raw.filter(r=>(!kind||r.kind===kind)&&matches(r,q,["id","actor","subject","text","category","kind","state","note"]));$("case-count").textContent="顯示 "+fmt(rows.length)+" / "+fmt(raw.length)+" 筆已載入紀錄";table($("case-table"),rows,[["案件",r=>"#"+r.id],["類型",r=>nameOf(kinds,r.kind)],["類別",r=>nameOf(categories,r.category)],["狀態",r=>status(r.state)],["原始訊息",r=>clip(r.text)],["時間",r=>when(r.at)],["詳情",r=>button("查看",()=>details(r,true))]],true)}
function renderIncidents(){const q=$("incident-search").value.trim().toLocaleLowerCase(),state=$("incident-state").value;const rows=data.incidents.filter(r=>(!state||r.state===state)&&matches(r,q,["id","type","subject","location","detail","state"]));$("incident-count").textContent="顯示 "+fmt(rows.length)+" / "+fmt(data.incidents.length)+" 筆已載入紀錄";table($("incident-table"),rows,[["事件",r=>"#"+r.id],["類型",r=>nameOf(eventTypes,r.type)],["區塊",r=>clip(r.location)],["狀態",r=>status(r.state)],["證據",r=>clip(r.detail)],["時間",r=>when(r.at)],["詳情",r=>button("查看",()=>details(r,false))]],false)}
function details(r,isCase){$("detail-label").textContent=isCase?"MODERATION CASE":"SECURITY EVENT";$("detail-title").textContent=(isCase?"案件 #":"安全事件 #")+r.id;const target=$("detail-body");target.replaceChildren();const fields=isCase?[["類型",nameOf(kinds,r.kind)],["類別",nameOf(categories,r.category)],["狀態",nameOf(states,r.state)],["違規積分",fmt(r.points)],["玩家 UUID",r.subject],["提出者",r.actor],["時間",when(r.at)],["政策識別",r.policy]]:[["類型",nameOf(eventTypes,r.type)],["狀態",nameOf(states,r.state)],["行為者 UUID",r.subject],["位置",r.location],["時間",when(r.at)]];const dl=element("dl","detail-fields");for(const [k,v] of fields){const pair=element("div","detail-field");pair.append(element("dt","",k),element("dd","",text(v)));dl.append(pair)}target.append(dl);const blocks=isCase?[["原始訊息",r.text],["初審結果",r.initial],["複核結果",r.review],["處理備註",r.note]]:[["事件證據",r.detail]];for(const [k,v] of blocks){const s=element("section","detail-section");s.append(element("h3","",k),element("pre","",text(v)));target.append(s)}if(!$("detail").open){$("detail").showModal();$("detail-body").scrollTop=0;$("detail-close").focus({preventScroll:true})}}
function render(){const s=data.stats;
  const watched=["m-messages","m-blocked","m-pending","m-incidents"];
  const before=watched.map(id=>$(id).textContent);
  $("shift-pending").textContent=fmt(s.pending);
  $("shift-open").textContent=fmt(data.incidents.filter(r=>r.state==="OPEN").length);$("m-messages").textContent=fmt(s.messages);$("m-blocked").textContent=fmt(s.blocked);$("m-pending").textContent=fmt(s.pending);$("m-incidents").textContent=fmt(data.incidents.length);$("nav-pending").textContent=fmt(s.pending);$("m-cost").textContent=money(s.estimatedUsd);$("m-requests").textContent=fmt(s.requests);$("m-errors").textContent=fmt(s.errors);renderDistribution(s);nodes();activity($("recent-cases"),data.cases,true);activity($("recent-incidents"),data.incidents,false);renderCases();renderIncidents();const rate=s.requests?((s.errors/s.requests)*100).toFixed(1)+"%":"—";$("api-metrics").replaceChildren(metric("今日請求",fmt(s.requests),"資料庫累計","pulse"),metric("API 錯誤",fmt(s.errors),"已記錄失敗次數","alert","red"),metric("錯誤比例",rate,"錯誤次數 / 請求次數","pulse","amber"),metric("估計費用",money(s.estimatedUsd),"USD · 依設定費率","file"));const parts=[["輸入 Token",fmt(s.inputTokens)],["輸出 Token",fmt(s.outputTokens)],["合計 Token",fmt(s.inputTokens+s.outputTokens)]];$("api-details").replaceChildren(...parts.map(([k,v])=>{const e=element("div");e.append(element("span","",k),element("strong","",v));return e}));const now=data.generatedAt;$("date-label").textContent=date.format(now)+" · UTC+8";$("last-updated").textContent="快照產生於 "+clock.format(now);
  watched.forEach((id,i)=>{const e=$(id);if(before[i]!=="—"&&before[i]!==e.textContent){
    e.classList.remove("sample-changed");void e.offsetWidth;e.classList.add("sample-changed");
  }});
}
function validate(payload){if(!payload||typeof payload!=="object")throw Error("資料格式不符");const {generatedAt,stats,cases,history,incidents,network}=payload;const keys=["messages","blocked","uncertain","pending","requests","errors","inputTokens","outputTokens","estimatedUsd"];if(!validTime(generatedAt)||!stats||!keys.every(k=>Number.isFinite(stats[k])&&stats[k]>=0)||stats.blocked+stats.uncertain>stats.messages||![cases,history,incidents].every(a=>Array.isArray(a)&&a.every(r=>r&&Number.isSafeInteger(r.id)&&validTime(r.at)))||!network||(network.truncated!==undefined&&typeof network.truncated!=="boolean")||!Array.isArray(network.readyNodes)||!network.readyNodes.every(v=>typeof v==="string"))throw Error("資料格式不符");return {generatedAt,stats,cases,history,incidents,network}}
function clearSensitive(){if($("detail").open)$("detail").close();for(const id of ["distribution","nodes-small","node-list","recent-cases","recent-incidents","case-table","incident-table","api-metrics","api-details","detail-body"])$(id).replaceChildren();for(const id of ["m-messages","m-blocked","m-pending","m-incidents","m-cost","m-requests","m-errors","nav-pending","shift-pending","shift-open","network-limit","case-count","incident-count","network-summary","date-label","detail-title"])$(id).textContent="—";for(const id of ["case-search","case-kind","incident-search","incident-state"])$(id).value="";$("last-updated").textContent="尚未更新";$("data-error").hidden=true;$("data-error-text").textContent=""}
function lock(reason=""){sequence++;if(controller)controller.abort();controller=null;if(timer)clearInterval(timer);timer=null;busy=false;token="";data=null;clearSensitive();$("app").hidden=true;$("login").hidden=false;$("token").value="";$("login-button").disabled=false;$("refresh").disabled=false;$("login-status").textContent=reason;$("token").focus()}
async function refresh(initial=false){if(!token||busy)return;busy=true;const n=++sequence;controller=new AbortController();const active=controller;const deadline=setTimeout(()=>active.abort(),10000);$("refresh").disabled=true;if(initial){$("login-button").disabled=true;$("login-status").textContent="正在驗證管理 Token…"}else connection(false,"更新中");try{const r=await fetch("/api/dashboard",{headers:{Authorization:"Bearer "+token},cache:"no-store",credentials:"omit",redirect:"error",signal:active.signal});if(r.status===401){const e=Error("Token 無效或已變更。");e.unauthorized=true;throw e}if(!r.ok)throw Error("HTTP "+r.status);const payload=await r.json();if(n!==sequence)return;data=validate(payload);render();const old=Date.now()-data.generatedAt>90000;connection(old,old?"舊快照":"已更新");$("data-error").hidden=true;if(initial){$("login-status").textContent="";$("login").hidden=true;$("app").hidden=false;scope="pending";document.querySelectorAll("[data-case-scope]").forEach(b=>{const on=b.dataset.caseScope===scope;b.classList.toggle("active",on);b.setAttribute("aria-pressed",String(on))});setView("overview");if(timer)clearInterval(timer);timer=setInterval(()=>{if(!document.hidden)refresh()},30000)}}catch(e){if(n!==sequence)return;if(e.unauthorized){lock(e.message);return}if(initial){lock("讀取失敗，請確認後台版本與連線後重試。");return}connection(true,"資料可能過期");$("data-error-text").textContent="更新失敗，畫面保留上次成功讀取的資料。請重新整理。";$("data-error").hidden=false}finally{clearTimeout(deadline);active.abort();if(n===sequence){busy=false;controller=null;$("login-button").disabled=false;$("refresh").disabled=false}}}
$("login-form").addEventListener("submit",e=>{e.preventDefault();if(busy)return;token=$("token").value;$("token").value="";if(token)refresh(true)});
$("lock").addEventListener("click",()=>lock("已鎖定，管理資料已清除。"));
$("refresh").addEventListener("click",()=>refresh());
document.querySelectorAll("[data-view]").forEach(b=>b.addEventListener("click",()=>setView(b.dataset.view)));
document.querySelectorAll("[data-go]").forEach(b=>b.addEventListener("click",()=>setView(b.dataset.go)));
function selectCaseScope(next){
  scope=next;
  document.querySelectorAll("[data-case-scope]").forEach(b=>{
    const on=b.dataset.caseScope===scope;b.classList.toggle("active",on);b.setAttribute("aria-pressed",String(on));
  });
  if(data)renderCases();
}
document.querySelectorAll("[data-case-scope]").forEach(b=>b.addEventListener("click",()=>selectCaseScope(b.dataset.caseScope)));
for(const [id,next] of [["go-pending","pending"],["go-history","history"]]){
  $(id).addEventListener("click",()=>{
    if(!data)return;
    $("case-search").value="";$("case-kind").value="";selectCaseScope(next);setView("cases");
    $("page-title").focus({preventScroll:true});
  });
}
$("go-open").addEventListener("click",()=>{
  if(!data)return;
  $("incident-search").value="";$("incident-state").value="OPEN";setView("security");
  $("page-title").focus({preventScroll:true});
});
document.addEventListener("visibilitychange",()=>{if(!document.hidden&&data)refresh()});
for(const id of ["case-search","case-kind"])$(id).addEventListener(id==="case-kind"?"change":"input",()=>{if(data)renderCases()});
for(const id of ["incident-search","incident-state"])$(id).addEventListener(id==="incident-state"?"change":"input",()=>{if(data)renderIncidents()});
$("detail-close").addEventListener("click",()=>$("detail").close());
$("detail").addEventListener("close",()=>{$("detail-body").replaceChildren();$("detail-title").textContent="紀錄詳情"});

// Clear transient secrets and records before a page can enter the back-forward cache.
window.addEventListener("pagehide",()=>{if(token)lock();});

// The appeals room has a separate credential and never reuses the global read token.
(() => {
  const model={grant:"",snapshot:null,selected:null,filter:"all",generation:0,request:null,busy:false,stale:true,preview:null,openedAt:0,checkTimer:null,polling:false,composing:false};
  const validId=id=>Number.isSafeInteger(id)&&id>0;
  const receiptStates={uphold:"UPHELD", revoke:"REVOKED"};
  function segment(room){
    const appeal=room==="appeal";
    $("login-form").hidden=appeal;$("grant-form").hidden=!appeal;
    $("access-reader").setAttribute("aria-pressed",String(!appeal));
    $("access-appeal").setAttribute("aria-pressed",String(appeal));
    $("token").value="";$("grant").value="";$("login-status").textContent="";$("grant-status").textContent="";
    $(appeal?"grant":"token").focus({preventScroll:true});
  }
  $("access-reader").addEventListener("click",()=>{if(model.busy)reset("");segment("reader")});
  $("access-appeal").addEventListener("click",()=>{if(busy||token)lock();segment("appeal")});
  $("open-appeal-login").addEventListener("click",()=>{lock();segment("appeal")});
  function flash(message,tone="info"){
    const target=$("ap-status");target.dataset.tone=tone;target.textContent=message;
  }
  function controls(){
    const frozen=model.busy||model.stale;
    $("ap-refresh").disabled=model.busy;
    $("grant-submit").disabled=model.busy;
    for(const form of [$("ap-create-form"),$("ap-review-form")]){
      for(const field of form.elements)field.disabled=frozen&&(!model.polling||model.stale||field.tagName==="BUTTON");
    }
    $("appeal-app").setAttribute("aria-busy",String(model.busy));
  }
  function reset(reason){
    model.generation++;if(model.request)model.request.abort();if(model.checkTimer)clearInterval(model.checkTimer);
    Object.assign(model,{grant:"",snapshot:null,selected:null,filter:"all",request:null,busy:false,stale:true,preview:null,checkTimer:null,openedAt:0,polling:false,composing:false});
    if($("ap-confirm").open)$("ap-confirm").close();
    for(const id of ["ap-records","ap-file","ap-case","ap-count","ap-role","ap-intro","ap-confirm-copy","ap-confirm-reason","ap-eligible-note"])$(id).replaceChildren();
    $("ap-heading").textContent="申訴工作區";$("ap-detail-title").textContent="案件內容";$("ap-create").hidden=true;$("ap-review-form").hidden=true;
    $("ap-create-form").reset();$("ap-review-form").reset();flash("");controls();
    $("appeal-app").hidden=true;$("login").hidden=false;segment("appeal");$("grant-status").textContent=reason;
  }
  $("ap-lock").addEventListener("click",()=>reset("已鎖定，申訴憑證與紀錄已清除。"));
  function checkSnapshot(s){
    const okRow=r=>r&&validId(r.id)&&validTime(r.at)&&typeof r.category==="string"&&typeof r.canDecide==="boolean"
      &&typeof r.excerptTruncated==="boolean"&&Number.isSafeInteger(r.parentPoints)&&typeof r.parentEnforce==="boolean"&&["HOLD","VIOLATION"].includes(r.parentKind)
      &&["kind","state","reason","decisionReason","excerpt"].every(k=>typeof r[k]==="string");
    if(!s||!["player","reviewer"].includes(s.role)||!Array.isArray(s.cases)||s.cases.length>45||
      !s.cases.every(r=>okRow(r)&&r.kind==="APPEAL"&&validId(r.parent)&&["PENDING","UPHELD","REVOKED"].includes(r.state))||
      !Array.isArray(s.eligible)||s.eligible.length>45||!s.eligible.every(r=>okRow(r)&&["VIOLATION","HOLD"].includes(r.kind))||
      (s.role==="reviewer"&&s.eligible.length))throw Error("申訴資料格式不符。");
    return s;
  }
  function errCopy(code){
    return ({400:"案件編號或理由格式不符。",401:"憑證無效或已到期，請在遊戲內重新取得。",403:"此憑證沒有該操作的權限。",
      404:"此服務未開放申訴功能，或案件無法讀取。",405:"此服務未開放此項操作。",409:"案件狀態已變更或已經處理，請重新整理。",429:"請求過於頻繁，請稍後重試。"})[code]||"暫時無法連線。";
  }
  async function api(path,body){
    const ctrl=new AbortController();model.request=ctrl;
    const timeout=setTimeout(()=>ctrl.abort(),10000);
    try{
      const headers={Authorization:"Bearer "+model.grant};if(body)headers["Content-Type"]="application/json";
      const r=await fetch(path,{method:body?"POST":"GET",headers,body:body?JSON.stringify(body):undefined,
        credentials:"omit",cache:"no-store",redirect:"error",mode:"same-origin",signal:ctrl.signal});
      if(!r.ok){const e=Error(errCopy(r.status));e.status=r.status;throw e}
      return await r.json();
    }finally{clearTimeout(timeout);if(model.request===ctrl)model.request=null}
  }
  function filterRows(){
    const rows=model.snapshot.cases;
    return model.filter==="all"?rows:rows.filter(r=>(r.state==="PENDING")===(model.filter==="pending"));
  }
  function renderFile(){
    const s=model.snapshot,selected=s.cases.find(r=>r.id===model.selected);
    const target=$("ap-file");target.replaceChildren();$("ap-review-form").reset();
    $("ap-review-form").hidden=!(s.role==="reviewer"&&selected?.state==="PENDING"&&selected.canDecide&&!selected.excerptTruncated);
    $("ap-detail-title").textContent=selected?"申訴 #"+selected.id:"案件內容";
    if(!selected){target.append(empty("尚無選取案件","此清單尚無可檢視的申訴。"));return}
    const meta=element("div","ap-file-meta");meta.append(status(selected.state),element("span","","原案件 #"+selected.parent+" · "+nameOf(categories,selected.category)));target.append(meta);
    const dl=element("dl","ap-evidence");
    for(const [k,v] of [["提出時間",when(selected.at)],["原案件類型",nameOf(kinds,selected.parentKind)],["原案積分",fmt(selected.parentPoints)],["原案處理",selected.parentEnforce?"執行模式":"未設為執行"],[selected.excerptTruncated?"原文摘錄（已截斷）":"原案件文字",selected.excerpt],["申訴理由",selected.reason],["裁決理由",selected.decisionReason]]){
      dl.append(element("dt","",k),element("dd","",v||"未提供"));
    }
    target.append(dl);
    if(selected.excerptTruncated)target.append(element("p","ap-caution","原文過長，這裡只顯示節錄，不開放網頁裁決。請管理員從獲授權的完整案件紀錄核驗後再處理。"));
    else if(s.role==="reviewer"&&selected.state==="PENDING"&&!selected.canDecide)
      target.append(element("p","ap-caution","此憑證不能裁決這份申訴。請交由其他有權限的複核員處理。"));
  }
  function renderInbox(){
    const s=model.snapshot,rows=filterRows();const list=$("ap-records");list.replaceChildren();
    $("ap-count").textContent=rows.length+" 筆"+(s.casesTruncated?" · 僅最近清單":"");
    if(!rows.some(r=>r.id===model.selected))model.selected=rows[0]?.id??null;
    for(const b of document.querySelectorAll("[data-ap-filter]")){
      const on=b.dataset.apFilter===model.filter;b.classList.toggle("active",on);b.setAttribute("aria-pressed",String(on));
    }
    for(const row of rows){
      const b=button("",()=>{model.selected=row.id;renderInbox();$("ap-detail-title").focus({preventScroll:true})},"ap-record");
      b.dataset.apId=String(row.id);b.setAttribute("aria-pressed",String(row.id===model.selected));
      const label=element("span","");label.append(element("strong","","申訴 #"+row.id),element("small","",nameOf(categories,row.category)+" · "+when(row.at)));
      b.append(label,status(row.state));list.append(b);
    }
    if(!rows.length)list.append(empty("沒有符合條件的申訴","試試其他狀態篩選，或更新資料。"));
    renderFile();controls();
  }
  function renderRoom(){
    const prevId=model.selected,prevVerdict=$("ap-verdict").value,prevReason=$("ap-review-note").value;
    const s=model.snapshot,player=s.role==="player";
    $("ap-heading").textContent=player?"我的申訴":"申訴複核台";
    $("ap-intro").textContent=player?"查看自己的申訴、裁決與理由，或選擇原案件提出複核。":"檢視申訴原文與理由，確認案件及決定後送交伺服器。";
    $("ap-role").textContent=player?"玩家 · 個人案件":"複核員 · 審查權限";
    const prevCase=$("ap-case").value;$("ap-case").replaceChildren();
    $("ap-case").append(element("option","","請選擇原案件"));$("ap-case").firstChild.value="";
    for(const row of s.eligible){
      const o=element("option","","#"+row.id+" · "+nameOf(categories,row.category)+" · "+when(row.at));o.value=String(row.id);$("ap-case").append(o);
    }
    if(s.eligible.some(r=>String(r.id)===prevCase))$("ap-case").value=prevCase;
    else $("ap-reason").value="";
    $("ap-create").hidden=!player;$("ap-create-form").hidden=!s.eligible.length;
    $("ap-eligible-note").textContent=!s.eligible.length?"目前沒有可提出申訴的原案件。":s.eligibleTruncated?"目前只列出前 45 件可申訴的案件。":"每件原案件只從這份授權清單選取。";
    renderInbox();
    if(!model.stale&&model.selected===prevId&&!$("ap-review-form").hidden){
      $("ap-verdict").value=prevVerdict;$("ap-review-note").value=prevReason;
    }
  }
  async function read(initial=false,background=false){
    if(!model.grant||model.busy)return;
    const g=model.generation;model.busy=true;model.polling=background;controls();
    if(initial)$("grant-status").textContent="正在確認憑證…";else if(!background)flash("正在重新讀取…");
    try{
      const s=checkSnapshot(await api("/api/appeals"));if(g!==model.generation)return;
      const previous=model.snapshot;
      if(previous&&previous.role!==s.role){reset("授權身分已改變，請重新登入。");return}
      model.snapshot=s;model.stale=false;
      if(initial){model.openedAt=Date.now();model.checkTimer=setInterval(checkGrant,30000);model.filter=s.role==="reviewer"?"pending":"all";$("login").hidden=true;$("app").hidden=true;$("appeal-app").hidden=false;$("ap-heading").focus({preventScroll:true});window.scrollTo(0,0)}
      if(!background||JSON.stringify(previous)!==JSON.stringify(s))renderRoom();
      if(!background)flash("已讀取清單 · "+clock.format(Date.now()),"ok");
    }catch(e){
      if(g!==model.generation)return;
      if(initial||e.status===401||e.status===403){reset(e.message&&e.status?e.message:"無法載入申訴服務，請確認設定後重試。");return}
      model.stale=true;flash("更新失敗，保留上次紀錄並暫停送出。"+(e.status?e.message:""),"error");
    }finally{if(g===model.generation){model.busy=false;model.polling=false;controls()}}
  }
  $("grant-form").addEventListener("submit",e=>{e.preventDefault();if(model.busy)return;model.grant=$("grant").value.trim();$("grant").value="";if(model.grant)read(true)});
  $("ap-refresh").addEventListener("click",()=>read());
  function checkGrant(){
    if(!model.grant||!model.openedAt)return;
    if(Date.now()-model.openedAt>=600000){reset("本頁工作階段已鎖定。請重新取得憑證。");return}
    if(!document.hidden&&!model.busy&&!model.stale&&!model.composing&&!$("ap-confirm").open)read(false,true);
  }
  document.addEventListener("visibilitychange",()=>{if(!document.hidden)checkGrant()});
  for(const b of document.querySelectorAll("[data-ap-filter]"))b.addEventListener("click",()=>{if(!model.busy&&model.snapshot){model.filter=b.dataset.apFilter;renderInbox()}});
  function preview(decide){
    if(!model.snapshot||model.busy||model.stale)return;
    const s=model.snapshot,field=$(decide?"ap-review-note":"ap-reason"),reason=field.value.trim();
    if(!reason||reason.length>240){field.setCustomValidity("理由必須介於 1 至 240 字元。");field.reportValidity();return}
    const caseId=decide?model.selected:Number($("ap-case").value);
    const decision=$("ap-verdict").value;
    if(decide?!(s.role==="reviewer"&&s.cases.some(r=>r.id===caseId&&r.state==="PENDING"&&r.canDecide&&!r.excerptTruncated)&&Object.hasOwn(receiptStates,decision)):
      !(s.role==="player"&&s.eligible.some(r=>r.id===caseId)))return;
    model.preview={caseId,reason,...(decide?{decision}:{})};
    $("ap-confirm-title").textContent=decide?"確認裁決":"確認提出申訴";
    $("ap-confirm-copy").textContent=decide?"申訴 #"+caseId+" · "+(decision==="uphold"?"維持原判":"撤銷原判")+"。此決定將寫入案件紀錄。":"針對原案件 #"+caseId+" 提出申訴，送出後將取得新的申訴編號。";
    $("ap-confirm-reason").textContent=reason;$("ap-confirm").showModal();$("ap-cancel").focus({preventScroll:true});
  }
  for(const id of ["ap-reason","ap-review-note"]){$(id).maxLength=240;$(id).addEventListener("compositionstart",()=>{model.composing=true});$(id).addEventListener("compositionend",()=>{model.composing=false});$(id).addEventListener("input",()=>$(id).setCustomValidity(""))}
  $("ap-create-form").addEventListener("submit",e=>{e.preventDefault();preview(false)});
  $("ap-review-form").addEventListener("submit",e=>{e.preventDefault();preview(true)});
  $("ap-cancel").addEventListener("click",()=>$("ap-confirm").close());
  $("ap-confirm").addEventListener("close",()=>{model.preview=null;$("ap-confirm-copy").textContent="";$("ap-confirm-reason").textContent=""});
  async function send(){
    const draft=model.preview;if(!draft||model.busy||model.stale)return;
    model.preview=null;$("ap-confirm").close();
    const g=model.generation;let id=null;
    model.busy=true;model.stale=true;controls();flash("正在送出，請勿重複操作。");
    try{
      const result=await api(draft.decision?"/api/appeals/decision":"/api/appeals",draft);
      if(g!==model.generation)return;
      if(!validId(result?.id)||(draft.decision&&result.id!==draft.caseId))throw Error("無法辨識回執");
      id=result.id;$("ap-create-form").reset();$("ap-review-form").reset();
      const next=checkSnapshot(await api("/api/appeals"));if(g!==model.generation)return;
      model.snapshot=next;model.filter="all";model.selected=id;model.stale=false;renderRoom();
      const record=next.cases.find(r=>r.id===id);
      if(record&&(draft.decision?record.state===receiptStates[draft.decision]:record.parent===draft.caseId)){
        flash((draft.decision?"已確認裁決 · 申訴 #":"已確認收到申訴 #")+id+"。","ok");
      }else{model.stale=true;flash("伺服器已回覆 #"+id+"，但這份清單未能核實狀態。請更新，不要重送。","warning")}
    }catch(e){
      if(g!==model.generation)return;
      if(e.status===401||e.status===403){reset((id?"已取得回執 #"+id+"；":"")+e.message);return}
      flash(id?"已取得回執 #"+id+"，尚未確認最新狀態。請更新，不要重送。":
        e.status?e.message+" 請先更新清單。":"送出結果不明。請先更新清單確認，不要重送。","error");
    }finally{if(g===model.generation){model.busy=false;model.polling=false;controls()}}
  }
  $("ap-send").addEventListener("click",send);
  window.addEventListener("pagehide",()=>{if(model.grant)reset("")});
})();
