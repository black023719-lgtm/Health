(function(){
'use strict';
var lang='ar';
/* =================== storage =================== */
var KEY='health-app-v1',mem=null,VERSION='3.9';
function load(){
  var d=null;
  try{d=JSON.parse(localStorage.getItem(KEY)||'null');}catch(e){d=mem;}
  d=d||{};
  ['meds','appts','vitals','hist'].forEach(function(k){if(!Array.isArray(d[k]))d[k]=[];});
  ['taken','skip','snz','profile','settings'].forEach(function(k){if(!d[k]||typeof d[k]!=='object'||Array.isArray(d[k]))d[k]={};});
  delete d.doctor;
  var now=Date.now();
  d.meds.forEach(function(m){if(!m.created)m.created=now;if(!m.form)m.form='tablet';if(m.qty==null)m.qty=1;});
  if(!d.settings.lang)d.settings.lang='ar';
  if(!d.settings.theme)d.settings.theme='light';
  if(!d.settings.snooze)d.settings.snooze=10;
  if(d.settings.alarm==null)d.settings.alarm=true;
  var auto={'من الملف الشخصي':1,'depuis le profil':1,'from profile':1},gone={};
  d.vitals=d.vitals.filter(function(v){if(v.type==='weight'&&auto[v.note]){gone[v.ts]=1;return false;}return true;});
  d.hist=d.hist.filter(function(e){return !(e.k==='vital'&&e.type==='weight'&&gone[e.ts]);});
  if(!d.histSeeded){seedHist(d);d.histSeeded=true;}
  return d;
}
function seedHist(d){
  var name={};d.meds.forEach(function(m){name[m.id]=m.name;});
  Object.keys(d.taken).forEach(function(k){Object.keys(d.taken[k]).forEach(function(id){var at=d.taken[k][id];if(typeof at==='number')d.hist.push({ts:at,k:'take',name:name[id]||'',id:id,day:k});});});
  Object.keys(d.skip).forEach(function(k){Object.keys(d.skip[k]).forEach(function(id){var at=d.skip[k][id];if(typeof at==='number')d.hist.push({ts:at,k:'skip',name:name[id]||'',id:id,day:k});});});
  d.vitals.forEach(function(v){d.hist.push({ts:v.ts,k:'vital',type:v.type,v:v.value});});
  d.hist.sort(function(a,b){return a.ts-b.ts;});
}
var S=load();
var dbDoc=null,saveT=null;
function save(){
  mem=S;
  if(S.hist.length>4000)S.hist=S.hist.slice(-4000);
  try{localStorage.setItem(KEY,JSON.stringify(S));}catch(e){}
  syncNative();
  laraSyncState();
  if(dbDoc){clearTimeout(saveT);saveT=setTimeout(function(){try{dbDoc.set({json:JSON.stringify(S),at:Date.now()}).catch(function(){});}catch(e){}},600);}
}
function log(e){e.ts=e.ts||Date.now();S.hist.push(e);}
function connectDb(){
  try{
    if(!window.claude||!window.claude.use)return;
    Promise.all([window.claude.use('db'),window.claude.use('user')]).then(function(r){
      var db=r[0],user=r[1];
      if(!db||!user)return;
      return user.id().then(function(id){
        if(!id)return;
        var doc=db.collection('data/users/'+id).doc('state');
        return doc.get().then(function(snap){
          var d=snap&&(typeof snap.data==='function'?snap.data():snap);
          if(d&&d.json){try{var x=JSON.parse(d.json);if(x&&x.meds){mem=x;try{localStorage.setItem(KEY,d.json);}catch(e){}S=load();applyLang();if(W&&!W.edit&&S.profile.name){W=null;renderWizard();}render();}}catch(e){}}
          dbDoc=doc;
          if(!(d&&d.json)&&(S.meds.length||S.vitals.length||S.appts.length))save();
        });
      });
    }).catch(function(){});
  }catch(e){}
}

/* =================== native bridge =================== */
function nativeOk(fn){return !!(window.Android&&typeof window.Android[fn]==='function');}
function syncNative(){
  try{
    if(!nativeOk('syncMeds'))return;
    if(nativeOk('setLang'))window.Android.setLang(lang);
    if(nativeOk('setSnoozeMinutes'))window.Android.setSnoozeMinutes(+S.settings.snooze||10);
    if(nativeOk('setAlarmMode'))window.Android.setAlarmMode(!!S.settings.alarm);
    var out=slots().map(function(s){
      return {id:'slot-'+s.time,time:s.time,label:fmtTime(s.time),meds:s.meds.map(function(m){return {id:m.id,name:m.name,dose:doseText(m),photo:m.photo||''};})};
    });
    window.Android.syncMeds(JSON.stringify(out));
    syncDone();
  }catch(e){}
}
function syncDone(){
  try{
    if(!nativeOk('setDone'))return;
    var k=todayKey(),ids=Object.keys(takenOn(k)).concat(Object.keys(mapOn('skip',k)));
    window.Android.setDone(k,JSON.stringify(ids));
  }catch(e){}
}

/* =================== constants & helpers =================== */
var FORMS={
  tablet:{name:'حبة',unit:'حبة'},capsule:{name:'كبسولة',unit:'كبسولة'},syrup:{name:'شراب',unit:'مل'},injection:{name:'حقنة',unit:'حقنة'},
  drops:{name:'قطرة',unit:'قطرة'},inhaler:{name:'بخاخ',unit:'بخة'},cream:{name:'مرهم أو كريم',unit:'دهان'},sachet:{name:'كيس أو فوار',unit:'كيس'},other:{name:'نوع آخر',unit:'جرعة'}
};
var UNITS=['ملغ','غ','ميكروغرام','مل','وحدة','٪'];
var TYPES={bp:{name:'ضغط الدم',unit:'ملم زئبق'},sugar:{name:'السكر',unit:'ملغ/دل'},weight:{name:'الوزن',unit:'كغ'},temp:{name:'الحرارة',unit:'°م'}};
var BLOOD=['','A+','A-','B+','B-','AB+','AB-','O+','O-'];
var repDay=null,tab='today',vType='bp',medSeg='meds',repDays=7,histDays=14,histFilter='all',sub=null;

function esc(s){return String(s==null?'':s).replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];});}
function pad(n){return (n<10?'0':'')+n;}
function dayKey(d){return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate());}
function todayKey(){return dayKey(new Date());}
function uid(){return Date.now().toString(36)+Math.random().toString(36).slice(2,7);}
function toLatinDigits(s){return String(s).replace(/[٠-٩]/g,function(c){return '٠١٢٣٤٥٦٧٨٩'.indexOf(c);});}
function sep(){return lang==='ar'?'، ':', ';}
function loc(){return LANGS[lang].loc;}
function fmtHM(h,m){var d=new Date(2000,0,1,h,m);try{return new Intl.DateTimeFormat(loc(),{hour:'numeric',minute:'2-digit',hour12:lang!=='fr'}).format(d);}catch(e){return (h%12||12)+':'+pad(m)+(h<12?' AM':' PM');}}
function fmtTime(hm){if(!hm)return '';var p=hm.split(':');return fmtHM(+p[0],+p[1]);}
function fmtClock(ts){var d=new Date(ts);return fmtHM(d.getHours(),d.getMinutes());}
function fmtDateObj(d,opt){try{return new Intl.DateTimeFormat(loc(),opt||{weekday:'long',day:'numeric',month:'long'}).format(d);}catch(e){return d.toDateString();}}
function fmtDate(iso){return fmtDateObj(new Date(iso+'T12:00'));}
function fmtStamp(ts){
  var d=new Date(ts),now=new Date(),y=new Date(now);y.setDate(now.getDate()-1);
  var day=d.toDateString()===now.toDateString()?t('اليوم'):(d.toDateString()===y.toDateString()?t('أمس'):fmtDateObj(d,{day:'numeric',month:'short'}));
  return day+' · '+fmtClock(ts);
}
function toast(msg){var el=document.getElementById('toast');el.textContent=msg;el.classList.add('on');clearTimeout(toast._t);toast._t=setTimeout(function(){el.classList.remove('on');},2200);}
function formOf(m){return FORMS[m.form]||FORMS.other;}
function doseText(m){
  var parts=[];
  if(m.amount)parts.push(m.amount+' '+(m.unit==='٪'?'%':t(m.unit||'ملغ')));
  var f=formOf(m),q=+m.qty||1;
  if(q===1&&m.form==='tablet')parts.push(t('حبة واحدة'));
  else if(q===1&&m.form==='capsule')parts.push(t('كبسولة واحدة'));
  else parts.push(q+' '+t('u_'+f.unit));
  if(m.note)parts.push(m.note);
  return parts.join(' · ');
}
function takenOn(k){return S.taken[k]||{};}
function mapOn(kind,k){if(!S[kind])S[kind]={};return S[kind][k]||{};}
function nowHM(){var n=new Date();return pad(n.getHours())+':'+pad(n.getMinutes());}
function minsSince(tm){var n=new Date(),p=tm.split(':');return n.getHours()*60+n.getMinutes()-(+p[0]*60+ +p[1]);}
function slots(){
  var g={};
  S.meds.forEach(function(m){(g[m.time]=g[m.time]||[]).push(m);});
  return Object.keys(g).sort().map(function(tm){return {time:tm,meds:g[tm].sort(function(a,b){return a.name<b.name?-1:1;})};});
}
/* status of every scheduled dose on day k */
function dayStatus(k){
  var isToday=k===todayKey(),hm=nowHM(),rows=[];
  var end=new Date(k+'T23:59:59').getTime();
  var tk=takenOn(k),sk=mapOn('skip',k),sz=mapOn('snz',k);
  slots().forEach(function(s){
    s.meds.forEach(function(m){
      if((m.created||0)>end)return;
      if(dayKey(new Date(m.created||0))===k&&!tk[m.id]&&!sk[m.id]){var c=new Date(m.created);if(pad(c.getHours())+':'+pad(c.getMinutes())>s.time)return;}
      var z=sz[m.id]||{},x={m:m,time:s.time,n:z.n||0};
      if(tk[m.id]){x.st='taken';x.at=tk[m.id];}
      else if(sk[m.id]){x.st='skipped';x.at=sk[m.id];}
      else if(isToday&&z.until&&z.until>Date.now()){x.st='snoozed';x.until=z.until;}
      else if(isToday&&s.time>hm)x.st='upcoming';
      else if(isToday&&minsSince(s.time)<=120)x.st='due';
      else x.st='missed';
      rows.push(x);
    });
  });
  return rows;
}
function timesTxt(n){return lang==='ar'?(n===1?'مرة':(n===2?'مرتين':n+' مرات')):n;}
function statusPill(x){
  var s,c='';
  if(x.st==='taken')s=typeof x.at==='number'?t('أكّدت · {0}',fmtClock(x.at)):t('أكّدت');
  else if(x.st==='skipped'){s=t('أوقفت التنبيه');c=' warnp';}
  else if(x.st==='snoozed'){s=t('مؤجلة حتى {0}',fmtClock(x.until));c=' wait';}
  else if(x.st==='upcoming'){s=t('قادمة');c=' wait';}
  else if(x.st==='due'){s=t('حان وقتها');c=' warnp';}
  else {s=t('فاتت');c=' miss';}
  if(x.n&&x.st!=='snoozed')s+=' · '+t('أُجّلت {0}',timesTxt(x.n));
  return '<span class="pill'+c+'">'+esc(s)+'</span>';
}
function nextSlot(){
  var day=dayStatus(todayKey());
  var sn=day.filter(function(x){return x.st==='snoozed';}).sort(function(a,b){return a.until-b.until;});
  var open=day.filter(function(x){return x.st==='upcoming'||x.st==='due';});
  var late=open.filter(function(x){return x.st==='due';}).sort(function(a,b){return a.time<b.time?1:-1;});
  if(late.length){var t1=late[0].time;return {time:t1,meds:late.filter(function(x){return x.time===t1;}).map(function(x){return x.m;})};}
  if(sn.length){var u=sn[0].time;var l=sn.filter(function(x){return x.time===u;});return {time:u,snoozed:true,until:l[0].until,meds:l.map(function(x){return x.m;})};}
  var up=open.sort(function(a,b){return a.time<b.time?-1:1;});
  if(up.length){var v=up[0].time;return {time:v,meds:up.filter(function(x){return x.time===v;}).map(function(x){return x.m;})};}
  return null;
}
function upcomingAppts(){var k=todayKey();return S.appts.filter(function(a){return a.date>=k;}).sort(function(a,b){return (a.date+a.time)<(b.date+b.time)?-1:1;});}
function lastVital(type){var l=S.vitals.filter(function(v){return v.type===type;});return l.length?l[l.length-1]:null;}
function bpStatus(v){var p=String(v).split('/');var s=+p[0],d=+p[1];if(!s||!d)return '';if(s>=140||d>=90)return 'مرتفع';if(s<90||d<60)return 'منخفض';if(s>=130||d>=85)return 'أعلى من الطبيعي قليلاً';return 'طبيعي';}
function sugarStatus(v){v=+v;if(!v)return '';if(v<70)return 'منخفض';if(v>180)return 'مرتفع';return 'ضمن المعتاد';}
function vitalStatus(type,val){return type==='bp'?bpStatus(val):(type==='sugar'?sugarStatus(val):'');}
function okStatus(s){return s==='طبيعي'||s==='ضمن المعتاد';}
function greeting(){return new Date().getHours()<12?t('صباح الخير'):t('مساء الخير');}

var I={
  lara:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l1.8 4.7L18.5 9.5l-4.7 1.8L12 16l-1.8-4.7L5.5 9.5l4.7-1.8z"/><path d="M19 15l.8 2 2 .8-2 .8-.8 2-.8-2-2-.8 2-.8z"/></svg>',
  pill:'<svg aria-hidden="true" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="8" width="18" height="8" rx="4"/><path d="M12 8v8"/></svg>',
  syrup:'<svg aria-hidden="true" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M9 3h6v3l2 3v11a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V9l2-3z"/><path d="M7 13h10"/></svg>',
  drop:'<svg aria-hidden="true" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3s6 7 6 11a6 6 0 0 1-12 0c0-4 6-11 6-11z"/></svg>',
  syringe:'<svg aria-hidden="true" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M18 2l4 4M20 4l-9 9M15 5l4 4M10 8l6 6-7 7H3v-6z"/></svg>',
  cal:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="5" width="18" height="16" rx="2"/><path d="M3 10h18M8 3v4M16 3v4"/></svg>',
  pulse:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M3 12h4l3-7 4 14 3-7h4"/></svg>',
  report:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M6 3h9l4 4v14H6z"/><path d="M14 3v5h5M9 13h7M9 17h5"/></svg>',
  sun:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/></svg>',
  hist:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5M12 7v5l3 2"/></svg>',
  gear:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z"/></svg>',
  bot:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="4" y="8" width="16" height="12" rx="3"/><path d="M12 8V4M9 4h6"/><circle cx="9" cy="14" r="1.2" fill="currentColor"/><circle cx="15" cy="14" r="1.2" fill="currentColor"/><path d="M2 13v3M22 13v3"/></svg>',
  doc:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5"/><path d="M12 11v6"/><path d="M9.5 14.5 12 17l2.5-2.5"/></svg>',
  share:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="m8.6 13.5 6.8 4"/><path d="m15.4 6.5-6.8 4"/></svg>',
  user:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="8" r="4"/><path d="M4 21c1-4 4-6 8-6s7 2 8 6"/></svg>',
  db:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/></svg>',
  plus:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M12 5v14M5 12h14"/></svg>',
  trash:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/></svg>',
  edit:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 20h4L19 9l-4-4L4 16z"/></svg>',
  cam:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 8h3l2-3h6l2 3h3v11H4z"/><circle cx="12" cy="13" r="3.5"/></svg>',
  phone:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a1 1 0 0 1-1 1A15 15 0 0 1 4 5a1 1 0 0 1 1-1z"/></svg>',
  check:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12l5 5 9-10"/></svg>',
  clock:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
  key:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="4" y="10" width="16" height="11" rx="2"/><path d="M8 10V7a4 4 0 0 1 8 0v3"/></svg>',
  out:'<svg aria-hidden="true" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M15 4h4v16h-4M10 8l-4 4 4 4M6 12h10"/></svg>',
  heart:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20s-7-4.5-9-9a4.8 4.8 0 0 1 9-3 4.8 4.8 0 0 1 9 3c-2 4.5-9 9-9 9z"/><path d="M5 12h3l2-3 2 5 2-2h5"/></svg>',
  drops:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M8 4s4 4.5 4 7.5a4 4 0 0 1-8 0C4 8.5 8 4 8 4z"/><path d="M16 9s3 3.4 3 5.6a3 3 0 0 1-6 0c0-2.2 3-5.6 3-5.6z"/></svg>',
  scale:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M12 4v16M6 20h12M5 7h14M12 4l-1 3h2z"/><path d="M5 7l-3 7a3 3 0 0 0 6 0zM19 7l-3 7a3 3 0 0 0 6 0z"/></svg>',
  thermo:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M14 14.8V5a2 2 0 0 0-4 0v9.8a4 4 0 1 0 4 0z"/><path d="M12 9v7"/></svg>',
  doses:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
  okCircle:'<svg aria-hidden="true" width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="M8 12l3 3 5-6"/></svg>',
  more:'<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="currentColor"><circle cx="5" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="19" cy="12" r="2"/></svg>'
};
/* chevron pointing "back" (toward the start edge) and "forward" for the current direction */
function chev(forward){var rtl=lang==='ar';var right=forward?!rtl:rtl;return '<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="'+(right?'M9 6l6 6-6 6':'M15 6l-6 6 6 6')+'"/></svg>';}
function formIcon(f){return f==='syrup'?I.syrup:(f==='drops'?I.drop:(f==='injection'?I.syringe:I.pill));}
function thumb(m,big){return '<span class="thumb'+(big?' lg':'')+'">'+(m.photo?'<img alt="" src="'+esc(m.photo)+'">':formIcon(m.form))+'</span>';}

/* =================== account: password, photo =================== */
function sha256(str){
  function rr(n,x){return (x>>>n)|(x<<(32-n));}
  var K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
  var H=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  var b=unescape(encodeURIComponent(str)),bytes=[],i;
  for(i=0;i<b.length;i++)bytes.push(b.charCodeAt(i));
  var l=bytes.length*8;bytes.push(0x80);while(bytes.length%64!==56)bytes.push(0);
  for(i=7;i>=0;i--)bytes.push(i>=4?0:(l>>>(i*8))&255);
  for(var o=0;o<bytes.length;o+=64){
    var w=[],j;for(j=0;j<16;j++)w[j]=(bytes[o+j*4]<<24)|(bytes[o+j*4+1]<<16)|(bytes[o+j*4+2]<<8)|bytes[o+j*4+3];
    for(j=16;j<64;j++){var s0=rr(7,w[j-15])^rr(18,w[j-15])^(w[j-15]>>>3),s1=rr(17,w[j-2])^rr(19,w[j-2])^(w[j-2]>>>10);w[j]=(w[j-16]+s0+w[j-7]+s1)|0;}
    var a=H[0],bb=H[1],c=H[2],d=H[3],e=H[4],f=H[5],g=H[6],h=H[7];
    for(j=0;j<64;j++){var S1=rr(6,e)^rr(11,e)^rr(25,e),ch=(e&f)^(~e&g),t1=(h+S1+ch+K[j]+w[j])|0,S0=rr(2,a)^rr(13,a)^rr(22,a),mj=(a&bb)^(a&c)^(bb&c),t2=(S0+mj)|0;h=g;g=f;f=e;e=(d+t1)|0;d=c;c=bb;bb=a;a=(t1+t2)|0;}
    H[0]=(H[0]+a)|0;H[1]=(H[1]+bb)|0;H[2]=(H[2]+c)|0;H[3]=(H[3]+d)|0;H[4]=(H[4]+e)|0;H[5]=(H[5]+f)|0;H[6]=(H[6]+g)|0;H[7]=(H[7]+h)|0;
  }
  return H.map(function(x){return ('00000000'+(x>>>0).toString(16)).slice(-8);}).join('');
}
function hashPw(pw,salt){return sha256(salt+'|'+pw);}
function normAns(a){return toLatinDigits(String(a||'')).trim().toLowerCase().replace(/\s+/g,' ');}
var SECQ=['ما اسم والدتك؟','ما اسم أول مدرسة درست فيها؟','ما اسم المدينة التي وُلدت فيها؟','ما اسم أقرب صديق لك في الطفولة؟','ما هو طعامك المفضل؟'];
function hasPw(){return !!(S.auth&&S.auth.hash);}
function avatarHtml(size){var p=S.profile;size=size||60;return '<span class="thumb" style="width:'+size+'px;height:'+size+'px;border-radius:'+(size/2)+'px">'+(p.photo?'<img alt="" src="'+esc(p.photo)+'">':I.user)+'</span>';}
var locked=false;
function renderLock(mode){
  var el=document.getElementById('lock');
  if(!locked){if(el)el.remove();return;}
  if(!el){el=document.createElement('div');el.id='lock';el.className='wiz';el.setAttribute('role','dialog');el.setAttribute('aria-modal','true');document.body.appendChild(el);}
  var p=S.profile,a=S.auth||{},h='<div class="in" style="justify-content:center">';
  h+='<div style="display:flex;flex-direction:column;align-items:center;gap:10px;text-align:center">'+avatarHtml(84)+'<h2>'+(p.name?esc(p.name):'Health')+'</h2></div>';
  if(mode==='forgot'){
    h+='<p class="lead">'+t('أجب عن سؤال الأمان لتعيين كلمة مرور جديدة.')+'</p><p class="t">'+esc(t(a.q||''))+'</p>'+
       '<label class="l">'+t('إجابتك')+'<input id="lk_ans" autocomplete="off"></label>'+
       '<label class="l">'+t('كلمة المرور الجديدة')+'<input id="lk_new" type="password" autocomplete="new-password"></label>'+
       '<label class="l">'+t('أعد كتابة كلمة المرور')+'<input id="lk_new2" type="password" autocomplete="new-password"></label>'+
       '<button class="btn block" type="button" data-lk="reset">'+t('تعيين كلمة المرور')+'</button><button class="btn link" type="button" data-lk="back">'+t('رجوع')+'</button>';
  }else{
    h+='<p class="lead" style="text-align:center">'+t('أدخل كلمة المرور لفتح التطبيق')+'</p>'+
       '<label class="l"><span class="sr">'+t('كلمة المرور')+'</span><input id="lk_pw" type="password" autocomplete="current-password" placeholder="'+t('كلمة المرور')+'"></label>'+
       '<button class="btn block" type="button" data-lk="open">'+t('دخول')+'</button>'+
       (a.q?'<button class="btn link" type="button" data-lk="forgot">'+t('نسيت كلمة المرور؟')+'</button>':'');
  }
  el.innerHTML=h+'</div>';
  var f=el.querySelector('input');if(f)setTimeout(function(){try{f.focus();}catch(e){}},50);
}
function lockNow(){locked=true;closeDlg();renderLock();}
document.addEventListener('click',function(e){
  var b=e.target.closest('[data-lk]');if(!b)return;
  var k=b.dataset.lk,a=S.auth;
  if(k==='open'){var v=document.getElementById('lk_pw').value;if(hashPw(v,a.salt)===a.hash){locked=false;renderLock();render();}else{toast(t('كلمة المرور غير صحيحة'));document.getElementById('lk_pw').value='';}}
  else if(k==='forgot')renderLock('forgot');
  else if(k==='back')renderLock();
  else if(k==='reset'){
    var ans=normAns(document.getElementById('lk_ans').value),n1=document.getElementById('lk_new').value,n2=document.getElementById('lk_new2').value;
    if(hashPw(ans,a.salt)!==a.ans){toast(t('الإجابة غير صحيحة'));return;}
    if(n1.length<4){toast(t('كلمة المرور 4 أحرف أو أرقام على الأقل'));return;}
    if(n1!==n2){toast(t('كلمتا المرور غير متطابقتين'));return;}
    a.hash=hashPw(n1,a.salt);log({k:'pwReset'});save();locked=false;renderLock();render();toast(t('تم تعيين كلمة المرور الجديدة'));
  }
});
document.addEventListener('keydown',function(e){if(e.key==='Enter'&&locked){var b=document.querySelector('#lock [data-lk="open"],#lock [data-lk="reset"]');if(b){e.preventDefault();b.click();}}});
function pwFormHtml(needOld){
  var a=S.auth||{};
  return (needOld?'<label class="l">'+t('كلمة المرور الحالية')+'<input name="old" type="password" required autocomplete="current-password"></label>':'')+
    '<label class="l">'+t('كلمة المرور الجديدة')+'<input name="pw" type="password" required minlength="4" autocomplete="new-password"></label><p class="s" style="margin:-6px 0 0">'+t('4 أحرف أو أرقام على الأقل.')+'</p>'+
    '<label class="l">'+t('أعد كتابة كلمة المرور')+'<input name="pw2" type="password" required autocomplete="new-password"></label>'+
    '<label class="l">'+t('سؤال الأمان')+'<select name="q">'+SECQ.map(function(q){return '<option value="'+esc(q)+'"'+(q===a.q?' selected':'')+'>'+esc(t(q))+'</option>';}).join('')+'</select></label><p class="s" style="margin:-6px 0 0">'+t('ستجيب عنه إن نسيت كلمة المرور.')+'</p>'+
    '<label class="l">'+t('إجابتك')+'<input name="ans" required autocomplete="off"></label>';
}
function savePwFromForm(f){
  var a=S.auth||{};
  if(f.elements.old&&hashPw(val(f,'old'),a.salt)!==a.hash){toast(t('كلمة المرور الحالية غير صحيحة'));return false;}
  var pw=f.elements.pw.value,pw2=f.elements.pw2.value;
  if(pw.length<4){toast(t('كلمة المرور 4 أحرف أو أرقام على الأقل'));return false;}
  if(pw!==pw2){toast(t('كلمتا المرور غير متطابقتين'));return false;}
  var salt=uid()+uid();
  S.auth={salt:salt,hash:hashPw(pw,salt),q:val(f,'q'),ans:hashPw(normAns(val(f,'ans')),salt)};
  log({k:a.hash?'pwChange':'pwSet'});
  toast(a.hash?t('تم تغيير كلمة المرور'):t('تم تعيين كلمة المرور'));
}

/* =================== TODAY =================== */
function ring(done,total,size){
  size=size||128;var r=size/2-10,c=2*Math.PI*r,p=total?done/total:0,h=size/2;
  return '<svg width="'+size+'" height="'+size+'" viewBox="0 0 '+size+' '+size+'" role="img" aria-label="'+done+'/'+total+'" style="flex:none">'+
    '<circle cx="'+h+'" cy="'+h+'" r="'+r+'" fill="none" stroke="currentColor" stroke-opacity=".25" stroke-width="12"/>'+
    '<circle cx="'+h+'" cy="'+h+'" r="'+r+'" fill="none" stroke="currentColor" stroke-width="12" stroke-linecap="round" stroke-dasharray="'+(c*p)+' '+c+'" transform="rotate(-90 '+h+' '+h+')"/>'+
    '<text x="50%" y="46%" text-anchor="middle" dominant-baseline="middle" fill="currentColor" font-size="30" font-weight="700" direction="ltr">'+done+'/'+total+'</text>'+
    '<text x="50%" y="68%" text-anchor="middle" fill="currentColor" opacity=".8" font-size="12">'+esc(t('جرعات اليوم'))+'</text></svg>';
}
function vToday(){
  var k=todayKey(),day=dayStatus(k),a=upcomingAppts()[0],h='';
  var c={taken:0,skipped:0,missed:0,snoozed:0,upcoming:0,due:0};
  day.forEach(function(x){c[x.st]++;});
  var total=day.length,pf=S.profile;
  if(pf.name||pf.photo){
    var pinfo=[age(pf.birth),pf.blood?'\u2066'+pf.blood+'\u2069':'',condList(pf).slice(0,2).join(sep())].filter(Boolean).map(esc).join(' · ');
    h+='<section class="card pcard"><button type="button" class="pav" data-act="profPhoto" aria-label="'+t(pf.photo?'تغيير صورة المريض':'إضافة صورة المريض')+'">'+avatarHtml(58)+(pf.photo?'':'<span class="pcam">'+I.cam+'</span>')+'</button>'+
       '<button type="button" class="pinfo" data-act="openProfile"><span class="t" style="display:block;font-size:calc(17px*var(--fs,1))">'+esc(pf.name||t('ملفي'))+'</span><span class="s" style="display:block">'+(pinfo||t('الملف الشخصي'))+'</span></button>'+
       '<button type="button" class="icon-btn" data-act="openProfile" aria-label="'+t('الملف الشخصي')+'">'+chev(true)+'</button></section>';
  }
  if(!S.meds.length){
    h+='<section class="hero"><p class="k">'+t('ابدأ من هنا')+'</p><h2>'+t('أضف أدويتك')+'</h2><p>'+t('ليذكّرك التطبيق بمواعيدها كل يوم ويتابع التزامك.')+'</p>'+
       '<button class="btn light block" style="margin-top:12px" data-act="addMed">'+t('إضافة دواء')+'</button></section>';
  }else{
    var msg=(total&&c.taken===total)?t('أحسنت، أخذت كل جرعات اليوم'):(c.due?t('حان وقت جرعة لم تُسجَّل بعد'):(c.missed?t('لديك {0} جرعة فاتت ولم تُسجَّل',c.missed):(c.snoozed?t('لديك جرعة مؤجلة'):t('متبقٍ {0} جرعة اليوم',total-c.taken-c.skipped))));
    h+='<section class="hero" style="display:flex;align-items:center;gap:16px">'+ring(c.taken,total)+
       '<div class="grow"><p class="k">'+t('ملخص اليوم')+'</p><h2 style="font-size:calc(18px*var(--fs,1));line-height:1.5">'+esc(msg)+'</h2>'+
       '<div class="hstats"><span><b>'+c.taken+'</b>'+t('أُخذت')+'</span><span><b>'+(c.upcoming+c.snoozed+c.due)+'</b>'+t('متبقية')+'</span><span><b>'+(c.missed+c.skipped)+'</b>'+t('فاتت أو أُوقفت')+'</span></div></div></section>';
  }
  if(S.meds.length){
    var waiting=c.due+c.missed+c.snoozed+c.upcoming;
    var left=c.upcoming+c.snoozed+c.due;
    var yc=function(go,ic,col,lbl,num,sub){return '<button type="button" class="ycard c-'+col+'" data-go="'+go+'"><span class="hd"><span class="isq '+col+'">'+ic+'</span>'+lbl+'</span><b>'+num+'</b>'+(sub?'<span class="sub">'+sub+'</span>':'')+'</button>';};
    h+='<div class="grid2">'+
      yc('meds',I.pill,'purple',t('الأدوية المضافة'),S.meds.length,t('كلها نشطة'))+
      yc('meds',I.doses,'blue',t('جرعات اليوم'),total,t('{0} بانتظار التأكيد',waiting))+
      yc('history',I.okCircle,'green',t('تم تأكيدها'),c.taken,'')+
      yc('meds',I.clock,'orange',t('جرعات متبقية'),left,'')+
      '</div>';
  }
  var next=nextSlot();
  if(next){
    var late=!next.snoozed&&next.time<=nowHM();
    h+='<section class="card"><div class="slot-h"><p class="t">'+(next.snoozed?t('جرعة مؤجلة'):(late?t('جرعة متأخرة'):t('الجرعة القادمة')))+'</p><span class="pill'+(late?' warnp':'')+'">'+esc(next.snoozed?t('مؤجلة حتى {0}',fmtClock(next.until)):fmtTime(next.time))+'</span></div><div class="list">';
    next.meds.forEach(function(m){h+='<div class="row">'+thumb(m,true)+'<div class="grow"><p class="t" style="font-size:calc(17px*var(--fs,1))">'+esc(m.name)+'</p><p class="s">'+esc(doseText(m))+'</p></div></div>';});
    var ids=next.meds.map(function(m){return m.id;}).join(',');
    h+='</div><div class="acts"><button class="btn" data-act="doTake" data-id="'+ids+'">'+I.check+'<span>'+(next.meds.length>1?t('أخذتها كلها'):t('أخذته'))+'</span></button>'+
       (next.snoozed?'<button class="btn soft" data-act="doUnsnooze" data-id="'+ids+'">'+t('إلغاء التأجيل')+'</button>':'<button class="btn soft" data-act="snoozeMenu" data-id="'+ids+'">'+I.clock+'<span>'+t('تأجيل')+'</span></button>')+
       '<button class="btn soft" data-act="doSkip" data-id="'+ids+'" style="color:var(--danger)">'+t('إيقاف')+'</button></div></section>';
  }
  if(S.meds.length){
    h+='<div class="slot-h" style="margin-top:4px"><h2 class="sec" style="margin:0">'+t('أدوية اليوم')+'</h2><button class="btn sm link" data-go="meds">'+t('عرض الكل')+'</button></div><div class="mgrid2">';
    day.forEach(function(x){h+='<button type="button" class="mcard" data-act="doseMenu" data-id="'+x.m.id+'">'+thumb(x.m)+'<span class="t" style="display:block">'+esc(x.m.name)+'</span><span class="s">'+esc(fmtTime(x.time))+' · '+esc(doseText(x.m))+'</span>'+statusPill(x)+'</button>';});
    h+='</div>';
  }
  var tv=S.vitals.filter(function(v){return dayKey(new Date(v.ts))===k;});
  var VI={bp:['heart','rose'],sugar:['drops','blue'],weight:['scale','green'],temp:['thermo','orange']};
  h+='<div class="slot-h" style="margin-top:4px"><h2 class="sec" style="margin:0">'+t('قياساتك')+'</h2><button class="btn sm link" data-act="openVitals">'+t('فتح')+'</button></div><div class="grid2">';
  Object.keys(TYPES).forEach(function(ty){
    var tl=tv.filter(function(v){return v.type===ty;}),lv=tl[tl.length-1],st=lv?vitalStatus(ty,lv.value):'',isToday=!!lv;
    h+='<button type="button" class="ycard vt c-'+VI[ty][1]+'" data-act="'+(isToday?'editVital':'addVitalType')+'" data-id="'+(isToday?lv.id:ty)+'">'+
       '<span class="hd"><span class="isq '+VI[ty][1]+'">'+I[VI[ty][0]]+'</span>'+t(TYPES[ty].name)+'</span>'+
       '<b>'+(lv?esc(lv.value):'—')+'</b>'+
       (lv?'<span class="sub">'+t(TYPES[ty].unit)+'</span><span class="sub">'+(isToday?t('اليوم')+' · '+esc(fmtClock(lv.ts)):esc(fmtStamp(lv.ts)))+'</span>':'<span class="sub">'+t('اضغط للتسجيل')+'</span>')+
       (st?'<span class="pill'+(okStatus(st)?'':' miss')+'" style="margin-top:4px">'+t(st)+'</span>':'')+
       '</button>';
  });
  h+='</div>';
  if(tv.length>1){
    h+='<section class="card"><p class="t" style="margin-bottom:4px">'+t('كل قياسات اليوم')+'</p><div class="list">';
    tv.slice().reverse().forEach(function(v){h+='<div class="row" style="min-height:48px"><div class="grow"><p class="t">'+t(TYPES[v.type].name)+'</p><p class="s">'+esc(fmtClock(v.ts))+'</p></div><p class="t">'+esc(v.value)+'</p><button class="icon-btn" aria-label="'+t('تعديل القراءة')+'" data-act="editVital" data-id="'+v.id+'">'+I.edit+'</button></div>';});
    h+='</div></section>';
  }
  if(a)h+='<section class="card row"><span class="thumb">'+apptIcon(a)+'</span><div class="grow"><p class="s" style="margin:0">'+t('الموعد القادم')+'</p><p class="t">'+esc(apptTitle(a))+'</p><p class="s">'+esc(fmtDate(a.date))+' · '+esc(fmtTime(a.time))+'</p>'+apptPrep(a)+'</div></section>';
  return h;
}

/* =================== MEDS =================== */
function vMeds(){
  var h='<div class="seg" role="group"><button data-seg="meds" aria-pressed="'+(medSeg==='meds')+'">'+t('الأدوية')+'</button><button data-seg="vitals" aria-pressed="'+(medSeg==='vitals')+'">'+t('القياسات')+'</button></div>';
  return h+(medSeg==='meds'?vMedList():vVitals());
}
function vMedList(){
  var day=dayStatus(todayKey()),h='',byId={};
  day.forEach(function(x){byId[x.m.id]=x;});
  var total=day.length,done=day.filter(function(x){return x.st==='taken';}).length;
  if(S.meds.length){
    h+='<section class="card"><p class="t">'+t('أخذت {0} من {1} جرعات اليوم',done,total)+'</p><div class="bar" aria-hidden="true"><div style="width:'+(total?Math.round(done/total*100):0)+'%"></div></div></section>';
    slots().forEach(function(s){
      var open=s.meds.filter(function(m){var x=byId[m.id];return x&&x.st!=='taken'&&x.st!=='skipped';});
      h+='<section class="card"><div class="slot-h"><p class="time">'+esc(fmtTime(s.time))+'</p>'+(open.length>1?'<button class="btn sm" data-act="doTake" data-id="'+open.map(function(m){return m.id;}).join(',')+'">'+t('أخذتها كلها')+'</button>':'')+'</div><div class="list">';
      s.meds.forEach(function(m){
        var x=byId[m.id]||{st:'upcoming',m:m};
        var btn=(x.st==='taken'||x.st==='skipped')?'<button class="btn sm soft" data-act="doseMenu" data-id="'+m.id+'">'+(x.st==='taken'?t('تم'):t('أُوقف'))+'</button>':'<button class="btn sm" data-act="doTake" data-id="'+m.id+'">'+t('أخذته')+'</button>';
        h+='<div class="row">'+thumb(m)+'<div class="grow"><p class="t">'+esc(m.name)+'</p><p class="s">'+esc(doseText(m))+'</p>'+(x.st!=='upcoming'?statusPill(x):'')+'</div>'+btn+
           '<button class="icon-btn" aria-label="'+esc(t('خيارات {0}',m.name))+'" data-act="doseMenu" data-id="'+m.id+'">'+I.more+'</button></div>';
      });
      h+='</div></section>';
    });
  }else h+='<section class="card"><p class="empty">'+t('لم تضف أي دواء بعد.')+'</p></section>';
  h+='<div class="grid2"><button class="btn" data-act="addMed">'+I.plus+'<span>'+t('دواء واحد')+'</span></button><button class="btn soft" data-act="addGroup">'+I.plus+'<span>'+t('عدة أدوية معاً')+'</span></button></div>';
  h+='<p class="s" style="text-align:center">'+(window.Android?t('يصلك تنبيه فيه صورة الدواء وجرعته، مع أزرار: أخذته، تأجيل، إيقاف التنبيه.'):t('يظهر التذكير في وقت الجرعة ما دام التطبيق مفتوحاً.'))+'</p>';
  return h;
}
function vVitals(){
  var h='<div class="chips" role="group">';
  Object.keys(TYPES).forEach(function(k){h+='<button class="chip" aria-pressed="'+(k===vType)+'" data-vtype="'+k+'">'+t(TYPES[k].name)+'</button>';});
  h+='</div>';
  var tk=todayKey(),list=S.vitals.filter(function(v){return v.type===vType&&dayKey(new Date(v.ts))===tk;}),last=list[list.length-1];
  if(last){
    var st=vitalStatus(vType,last.value);
    h+='<section class="hero row" style="align-items:flex-end"><div class="grow"><p class="k">'+t('آخر قياس · {0}',t('اليوم')+' '+fmtClock(last.ts))+'</p><p class="big">'+esc(last.value)+'</p><p>'+t(TYPES[vType].unit)+'</p></div>'+(st?'<span class="tag">'+t(st)+'</span>':'')+'</section>';
    h+='<section class="card list">';
    list.slice().reverse().forEach(function(v){h+='<div class="row"><div class="grow"><p class="s" style="margin:0">'+esc(fmtClock(v.ts))+(v.note?' · '+esc(v.note):'')+'</p></div><p class="t">'+esc(v.value)+'</p><button class="icon-btn" aria-label="'+t('تعديل القراءة')+'" data-act="editVital" data-id="'+v.id+'">'+I.edit+'</button><button class="icon-btn" aria-label="'+t('حذف القراءة')+'" data-act="delVital" data-id="'+v.id+'">'+I.trash+'</button></div>';});
    h+='</section>';
  }else h+='<section class="card"><p class="empty">'+t('لم تسجّل {0} اليوم.',t(TYPES[vType].name))+'</p></section>';
  h+='<p class="s" style="text-align:center;margin:0">'+t('قياسات الأيام السابقة محفوظة في «السجل» و«التقرير».')+'</p>';
  h+='<button class="btn block" data-act="addVital">'+I.plus+'<span>'+t('تسجيل قياس جديد')+'</span></button>';
  return h;
}

/* =================== APPOINTMENTS =================== */
var AKINDS=[['doctor','زيارة طبيب'],['blood','تحليل دم'],['kidney','فحص الكلى'],['mri','رنين مغناطيسي'],['xray','أشعة'],['other','فحص آخر']];
function akind(a){return a.kind||'doctor';}
function apptTitle(a){var k=akind(a);if(k==='doctor')return a.doctor+(a.spec?' · '+a.spec:'');return lk(AKINDS,k)+(a.doctor?' · '+a.doctor:'');}
function apptIcon(a){var k=akind(a);return k==='doctor'?I.cal:(k==='blood'?I.drop:I.report);}
function apptPrep(a){return a.prep?'<p class="s prep">'+I.clock+'<span>'+t('التحضير: {0}',esc(a.prep))+'</span></p>':'';}
function vAppts(){
  var up=upcomingAppts(),k=todayKey(),h='';
  var past=S.appts.filter(function(a){return a.date<k;}).sort(function(a,b){return a.date<b.date?1:-1;}).slice(0,5);
  if(up.length){
    h+='<section class="card list">';
    up.forEach(function(a){h+='<div class="row"><span class="thumb">'+apptIcon(a)+'</span><div class="grow"><p class="t">'+esc(apptTitle(a))+'</p><p class="s">'+esc(fmtDate(a.date))+' · '+esc(fmtTime(a.time))+(a.place?' · '+esc(a.place):'')+'</p>'+apptPrep(a)+'</div><button class="icon-btn" aria-label="'+t('حذف الموعد')+'" data-act="delAppt" data-id="'+a.id+'">'+I.trash+'</button></div>';});
    h+='</section>';
  }else h+='<section class="card"><p class="empty">'+t('لا توجد مواعيد قادمة.')+'</p></section>';
  h+='<button class="btn block" data-act="addAppt">'+I.plus+'<span>'+t('موعد جديد')+'</span></button>';
  if(past.length){h+='<h2 class="sec">'+t('مواعيد سابقة')+'</h2><section class="card list">';past.forEach(function(a){h+='<div class="row"><div class="grow"><p class="t">'+esc(apptTitle(a))+'</p><p class="s">'+esc(fmtDate(a.date))+'</p></div></div>';});h+='</section>';}
  return h;
}

/* =================== HISTORY: day-by-day journal =================== */
function histText(e){
  var n=e.name||'',ty=TYPES[e.type];
  switch(e.k){
    case 'take':return t('أكّد أخذ {0}',n);
    case 'snooze':return t('أجّل {0} حتى {1}',n,e.until?fmtClock(e.until):'');
    case 'unsnooze':return t('ألغى تأجيل {0}',n);
    case 'skip':return t('أوقف تنبيه {0}',n);
    case 'undo':return t('تراجع عن {0}',n);
    case 'vital':return t('سجّل {0}: {1}',ty?t(ty.name):'',e.v+(ty?' '+t(ty.unit):''));
    case 'medAdd':return t('أضاف الدواء {0}',n);
    case 'medEdit':return t('عدّل الدواء {0}',n);
    case 'medDel':return t('حذف الدواء {0}',n);
    case 'appt':return t('أضاف موعداً مع {0}',n);
    case 'profile':return t('حدّث الملف الطبي');
    case 'pwSet':return t('عيّن كلمة مرور');
    case 'pwChange':return t('غيّر كلمة المرور');
    case 'pwReset':return t('أعاد تعيين كلمة المرور');
  }
  return '';
}
function histDot(k){return k==='take'?'':(k==='snooze'||k==='unsnooze'?'snz':(k==='skip'?'skp':(k==='vital'?'vit':'oth')));}
function firstDay(){
  var ts=Date.now();
  S.meds.forEach(function(m){if(m.created&&m.created<ts)ts=m.created;});
  S.vitals.forEach(function(v){if(v.ts<ts)ts=v.ts;});
  if(S.hist.length&&S.hist[0].ts<ts)ts=S.hist[0].ts;
  var d=new Date(ts);d.setHours(0,0,0,0);return d;
}
function vHistory(){
  var h='<div class="chips" role="group">';
  [['all','الكل'],['doses','الجرعات'],['vitals','القياسات']].forEach(function(f){h+='<button class="chip" aria-pressed="'+(histFilter===f[0])+'" data-hf="'+f[0]+'">'+t(f[1])+'</button>';});
  h+='</div>';
  if(!S.meds.length&&!S.vitals.length&&!S.hist.length)return h+'<section class="card"><p class="empty">'+t('لم يبدأ السجل بعد. سيُسجَّل هنا كل يوم: الجرعات التي أكّدتها أو أجّلتها أو أوقفتها، والقياسات التي سجّلتها.')+'</p></section>';
  var start=firstDay(),byDay={};
  S.hist.forEach(function(e){var k=e.day||dayKey(new Date(e.ts));(byDay[k]=byDay[k]||[]).push(e);});
  var now=new Date(),shown=0,more=false;
  for(var i=0;i<3660;i++){
    var d=new Date(now);d.setDate(now.getDate()-i);d.setHours(12,0,0,0);
    if(d<start)break;
    if(i>=histDays){more=true;break;}
    var k=dayKey(d),rows=dayStatus(k),ev=(byDay[k]||[]).slice().sort(function(a,b){return a.ts-b.ts;});
    var vit=S.vitals.filter(function(v){return dayKey(new Date(v.ts))===k;});
    if(histFilter==='doses'){vit=[];ev=ev.filter(function(e){return e.k!=='vital';});}
    if(histFilter==='vitals'){rows=[];ev=ev.filter(function(e){return e.k==='vital';});}
    if(!rows.length&&!vit.length&&!ev.length)continue;
    shown++;
    var counted=rows.filter(function(x){return x.st==='taken'||x.st==='skipped'||x.st==='missed';});
    var tk=counted.filter(function(x){return x.st==='taken';}).length;
    var pct=counted.length?Math.round(tk/counted.length*100):null;
    var snz=rows.reduce(function(a,x){return a+(x.n||0);},0);
    h+='<section class="card"><div class="slot-h"><p class="t">'+(i===0?t('اليوم')+' · ':'')+esc(fmtDate(k))+'</p>'+
       (rows.length?'<span class="pill'+(pct!=null&&pct<100?' miss':'')+'">'+(pct==null?t('لا جرعات'):t('التزام اليوم {0}٪',pct))+'</span>':'')+'</div>';
    if(rows.length){
      h+='<p class="s" style="margin:0 0 6px">'+[t('أكّدت أخذها')+' '+tk,t('أجّلتها')+' '+snz,t('أوقفت تنبيهها')+' '+rows.filter(function(x){return x.st==='skipped';}).length,t('فاتت دون تسجيل')+' '+rows.filter(function(x){return x.st==='missed';}).length].join(' · ')+'</p><div class="list">';
      rows.forEach(function(x){h+='<div class="row">'+thumb(x.m)+'<div class="grow"><p class="t">'+esc(x.m.name)+'</p><p class="s">'+esc(fmtTime(x.time))+' · '+esc(doseText(x.m))+'</p></div>'+statusPill(x)+'</div>';});
      h+='</div>';
    }
    if(vit.length){
      h+='<div class="list" style="margin-top:4px">';
      vit.forEach(function(v){var st=vitalStatus(v.type,v.value);h+='<div class="row"><span class="thumb">'+I.pulse+'</span><div class="grow"><p class="t">'+t(TYPES[v.type].name)+'</p><p class="s">'+esc(fmtClock(v.ts))+(v.note?' · '+esc(v.note):'')+'</p></div><div style="text-align:end"><p class="t">'+esc(v.value)+'</p>'+(st?'<span class="pill'+(okStatus(st)?'':' miss')+'">'+t(st)+'</span>':'')+'</div></div>';});
      h+='</div>';
    }
    if(ev.length){
      h+='<p class="t" style="margin-top:10px;font-size:calc(14px*var(--fs,1));color:var(--muted)">'+t('ما حدث بالترتيب')+'</p><ul class="tl">';
      ev.forEach(function(e){h+='<li><span class="dot '+histDot(e.k)+'"></span><time>'+esc(fmtClock(e.ts))+'</time><span>'+esc(histText(e))+'</span></li>';});
      h+='</ul>';
    }
    h+='</section>';
  }
  if(!shown)h+='<section class="card"><p class="empty">'+t('لا شيء في هذه المدة.')+'</p></section>';
  if(more)h+='<button class="btn soft block" data-act="moreHist">'+t('عرض أيام أقدم')+'</button>';
  return h;
}

/* =================== REPORT =================== */
function repSel(){
  if(repDay)return {days:1,end:new Date(repDay+'T12:00'),label:fmtDate(repDay),single:true};
  return {days:repDays,end:new Date(),label:repDays===1?t('اليوم'):repDays===7?t('آخر 7 أيام'):t('آخر 30 يوماً'),single:repDays===1};
}
function buildReport(days,end){
  var now=end||new Date(),out={days:[],due:0,taken:0,missed:0,skipped:0,snoozedTimes:0,vitals:{}};
  for(var i=0;i<days;i++){
    var d=new Date(now);d.setDate(now.getDate()-i);
    var k=dayKey(d),rows=dayStatus(k);
    rows.forEach(function(x){
      out.snoozedTimes+=x.n||0;
      if(x.st==='upcoming'||x.st==='due'||x.st==='snoozed')return;
      out.due++;
      if(x.st==='taken')out.taken++;else if(x.st==='skipped')out.skipped++;else out.missed++;
    });
    out.days.push({k:k,rows:rows});
  }
  var from=new Date(now);from.setDate(now.getDate()-days+1);from.setHours(0,0,0,0);
  var to=new Date(now);to.setHours(23,59,59,999);
  Object.keys(TYPES).forEach(function(ty){
    var l=S.vitals.filter(function(v){return v.type===ty&&v.ts>=from.getTime()&&v.ts<=to.getTime();});
    if(!l.length)return;
    var nums=l.map(function(v){return parseFloat(String(v.value).split('/')[0]);}).filter(function(x){return !isNaN(x);});
    var dia=ty==='bp'?l.map(function(v){return parseFloat(String(v.value).split('/')[1]);}).filter(function(x){return !isNaN(x);}):[];
    function avg(a){return a.length?Math.round(a.reduce(function(x,y){return x+y;},0)/a.length*10)/10:null;}
    out.vitals[ty]={count:l.length,avg:avg(nums),avgD:avg(dia),min:Math.min.apply(null,nums),max:Math.max.apply(null,nums),last:l[l.length-1]};
  });
  return out;
}
function dayDot(k){var c=dayStatus(k).filter(function(x){return x.st==='taken'||x.st==='skipped'||x.st==='missed';});if(!c.length)return 'var(--line)';var p=c.filter(function(x){return x.st==='taken';}).length/c.length;return p===1?'var(--brand)':(p>=.5?'#C98A2E':'var(--danger)');}
function vReport(){
  var sel=repSel(),r=buildReport(sel.days,sel.end),h='<div class="chips" role="group">';
  [[1,'اليوم'],[7,'آخر 7 أيام'],[30,'آخر 30 يوماً']].forEach(function(p){h+='<button class="chip" aria-pressed="'+(!repDay&&repDays===p[0])+'" data-rep="'+p[0]+'">'+t(p[1])+'</button>';});
  h+='</div>';
  h+='<p class="s" style="margin:4px 0 -4px">'+t('اختر يوماً لعرض تقريره')+'</p><div class="dstrip" role="group">';
  for(var di=6;di>=0;di--){var dd=new Date();dd.setDate(dd.getDate()-di);var dk=dayKey(dd),on=repDay===dk||(!repDay&&repDays===1&&di===0);
    h+='<button type="button" class="dbtn" data-rday="'+dk+'" aria-pressed="'+on+'" aria-label="'+esc(fmtDate(dk))+'"><small>'+esc(fmtDateObj(dd,{weekday:'short'}))+'</small><b>'+dd.getDate()+'</b><i style="background:'+dayDot(dk)+'"></i></button>';}
  h+='</div>';
  if(repDay)h+='<p class="t" style="margin:0">'+esc(sel.label)+'</p>';
  if(S.meds.length||S.vitals.length)h+='<button type="button" class="card botcta" data-act="openBot"><span class="isq teal">'+I.bot+'</span><span class="grow" style="text-align:start"><span class="t" style="display:block">'+t('المساعد الصحي')+'</span><span class="s" style="display:block">'+t('يشرح لك تقرير {0} بكلام بسيط',sel.label)+'</span></span>'+chev(true)+'</button>';
  if(!S.meds.length&&!S.vitals.length)return h+'<section class="card"><p class="empty">'+t('سيظهر هنا تقرير بالأدوية التي أخذتها والقياسات التي سجّلتها.')+'</p></section>';
  var pct=r.due?Math.round(r.taken/r.due*100):null;
  h+='<section class="hero"><p class="k">'+t('الالتزام بالأدوية')+'</p><p class="big"><span dir="ltr">'+(pct==null?'—':pct+'%')+'</span></p><p>'+(r.due?t('أكّدت أخذ {0} من {1} جرعة حان وقتها',r.taken,r.due):t('لم يحن وقت أي جرعة بعد'))+'</p>'+
     (r.due?'<div class="bar" style="background:rgba(255,255,255,.25)"><div style="width:'+pct+'%;background:currentColor"></div></div>':'')+'</section>';
  h+='<div class="grid2"><div class="card stat"><span class="s" style="margin:0">'+t('أكّدت أخذها')+'</span><b>'+r.taken+'</b></div>'+
     '<div class="card stat"><span class="s" style="margin:0">'+t('أجّلتها')+'</span><b>'+r.snoozedTimes+' <small class="s" style="font-weight:400">'+t('مرة')+'</small></b></div>'+
     '<div class="card stat"><span class="s" style="margin:0">'+t('أوقفت تنبيهها')+'</span><b style="color:'+(r.skipped?'var(--warn)':'inherit')+'">'+r.skipped+'</b></div>'+
     '<div class="card stat"><span class="s" style="margin:0">'+t('فاتت دون تسجيل')+'</span><b style="color:'+(r.missed?'var(--danger)':'inherit')+'">'+r.missed+'</b></div></div>';
  if(!sel.single&&S.meds.length){
    var days=r.days.slice(0,Math.min(repDays,14)).reverse();
    h+='<section class="card"><p class="t">'+t('الالتزام يوماً بيوم')+'</p><div class="chart" style="grid-template-columns:repeat('+days.length+',minmax(0,1fr))" role="img">';
    days.forEach(function(d){var c=d.rows.filter(function(x){return x.st==='taken'||x.st==='skipped'||x.st==='missed';});var p=c.length?c.filter(function(x){return x.st==='taken';}).length/c.length:0;var dd=new Date(d.k+'T12:00');
      h+='<div class="c"><div class="b" style="height:'+Math.max(4,Math.round(p*100))+'%;background:'+(c.length?(p===1?'var(--brand)':(p>=.5?'#C98A2E':'var(--danger)')):'var(--line)')+'"></div><span>'+dd.getDate()+'</span></div>';});
    h+='</div></section>';
  }
  if(sel.single){
    var d0=r.days[0],vit0=S.vitals.filter(function(v){return dayKey(new Date(v.ts))===d0.k;});
    h+='<h2 class="sec">'+t('تفاصيل اليوم')+'</h2><section class="card list">';
    if(!d0.rows.length&&!vit0.length)h+='<p class="empty" style="margin:0">'+t('لا توجد جرعات أو قياسات في هذا اليوم')+'</p>';
    d0.rows.forEach(function(x){h+='<div class="row">'+thumb(x.m)+'<div class="grow"><p class="t">'+esc(x.m.name)+'</p><p class="s">'+esc(fmtTime(x.time))+' · '+esc(doseText(x.m))+(x.st==='taken'&&typeof x.at==='number'?' · '+t('أُخذت {0}',esc(fmtClock(x.at))):'')+'</p></div>'+statusPill(x)+'</div>';});
    vit0.forEach(function(v){h+='<div class="row"><div class="grow"><p class="t">'+t(TYPES[v.type].name)+'</p><p class="s">'+esc(fmtClock(v.ts))+'</p></div><p class="t">'+esc(v.value)+' <span class="s">'+t(TYPES[v.type].unit)+'</span></p></div>';});
    h+='</section>';
  }
  var vk=Object.keys(r.vitals);
  if(vk.length&&!sel.single){
    h+='<h2 class="sec">'+t('القياسات في هذه المدة')+'</h2><section class="card list">';
    vk.forEach(function(ty){
      var v=r.vitals[ty],avg=ty==='bp'&&v.avgD!=null?Math.round(v.avg)+'/'+Math.round(v.avgD):v.avg,st=vitalStatus(ty,v.last.value);
      h+='<div class="row"><div class="grow"><p class="t">'+t(TYPES[ty].name)+'</p><p class="s">'+t('{0} قراءة · المتوسط {1} {2}',v.count,avg,t(TYPES[ty].unit))+(v.count>1&&ty!=='bp'?t(' · من {0} إلى {1}',v.min,v.max):'')+'</p></div>'+
         '<div style="text-align:end"><p class="t">'+esc(v.last.value)+'</p>'+(st?'<span class="pill'+(okStatus(st)?'':' miss')+'">'+t(st)+'</span>':'')+'</div></div>';
    });
    h+='</section>';
  }
  h+='<h2 class="sec">'+t('حفظ التقرير ومشاركته')+'</h2><div class="grid2">'+
     '<button class="btn soft" data-act="repSave" data-id="pdf">'+I.doc+'<span>'+t('تنزيل PDF')+'</span></button>'+
     '<button class="btn soft" data-act="repSave" data-id="docx">'+I.doc+'<span>'+t('تنزيل Word')+'</span></button></div>'+
     '<button class="btn block" data-act="repShare">'+I.share+'<span>'+t('مشاركة التقرير')+'</span></button>';
  return h;
}
function reportText(){
  var sel=repSel(),r=buildReport(sel.days,sel.end),p=S.profile,L=[];
  var W2={taken:t('أكّدت'),skipped:t('أوقفت التنبيه'),snoozed:t('جرعة مؤجلة'),upcoming:t('قادمة'),due:t('حان وقتها'),missed:t('فاتت')};
  L.push('Health'+(p.name?' — '+p.name:'')+' ('+sel.label+')');
  var cl=condList(p),al=algList(p);if(cl.length)L.push(t('أمراض مزمنة')+': '+cl.join(sep()));if(al.length)L.push(t('حساسية')+': '+al.join(sep()));
  if(r.due)L.push(t('الالتزام بالأدوية')+': '+Math.round(r.taken/r.due*100)+'% ('+r.taken+'/'+r.due+')');
  L.push(t('أكّدت أخذها')+': '+r.taken+' · '+t('أجّلتها')+': '+r.snoozedTimes+' · '+t('أوقفت تنبيهها')+': '+r.skipped+' · '+t('فاتت دون تسجيل')+': '+r.missed);
  Object.keys(r.vitals).forEach(function(ty){var v=r.vitals[ty];L.push(t(TYPES[ty].name)+': '+v.last.value+' '+t(TYPES[ty].unit)+' ('+v.count+')');});
  r.days.forEach(function(d){
    var vit=S.vitals.filter(function(v){return dayKey(new Date(v.ts))===d.k;});
    if(!d.rows.length&&!vit.length)return;
    L.push('');L.push(fmtDate(d.k)+':');
    d.rows.forEach(function(x){L.push('- '+x.m.name+' ('+fmtTime(x.time)+'): '+W2[x.st]+(x.st==='taken'&&typeof x.at==='number'?' '+fmtClock(x.at):'')+(x.n?' · '+t('أُجّلت {0}',timesTxt(x.n)):''));});
    vit.forEach(function(v){L.push('- '+t(TYPES[v.type].name)+': '+v.value);});
  });
  return L.join('\n');
}

/* =================== PROFILE =================== */
var COND=[['diabetes','السكري'],['bp','ضغط الدم المرتفع'],['heart','أمراض القلب'],['asthma','الربو أو حساسية الصدر'],['kidney','أمراض الكلى'],['thyroid','الغدة الدرقية'],['chol','ارتفاع الكوليسترول'],['epilepsy','الصرع'],['anemia','فقر الدم'],['joints','الروماتيزم أو المفاصل']];
var ALG=[['penicillin','البنسلين'],['aspirin','الأسبرين'],['nsaid','مسكنات الالتهاب مثل الإيبوبروفين'],['sulfa','أدوية السلفا'],['nuts','المكسرات'],['eggs','البيض'],['milk','الحليب'],['seafood','المأكولات البحرية'],['dust','الغبار أو حبوب اللقاح']];
var DTYPE=[['t1','النوع الأول','يحتاج إبر الإنسولين منذ البداية'],['t2','النوع الثاني','الأكثر شيوعاً، يُعالج غالباً بالحبوب'],['gest','سكري الحمل','يظهر أثناء الحمل'],['unk','لا أعرف','']];
var GENDERS=['ذكر','أنثى'],RELS=['الأب','الأم','الزوج أو الزوجة','الابن أو الابنة','الأخ أو الأخت','صديق'];
function lk(list,k){var x=list.filter(function(c){return c[0]===k;})[0];return x?t(x[1]):k;}
function condList(p){var l=(p.cond||[]).map(function(k){return k==='diabetes'&&p.dtype&&p.dtype!=='unk'?lk(COND,k)+' ('+lk(DTYPE,p.dtype)+')':lk(COND,k);});if(p.condOther)l.push(p.condOther);else if(p.conditions)l.push(p.conditions);return l;}
function algList(p){var l=(p.alg||[]).map(function(k){return lk(ALG,k);});if(p.algOther)l.push(p.algOther);else if(p.allergies)l.push(p.allergies);return l;}
function age(iso){if(!iso)return '';var b=new Date(iso+'T00:00'),n=new Date();var a=n.getFullYear()-b.getFullYear();if(n<new Date(n.getFullYear(),b.getMonth(),b.getDate()))a--;return a>=0?t('{0} سنة',a):'';}
function vProfile(){
  var p=S.profile,h='<button class="btn sm link" data-act="closeSub" style="align-self:flex-start">'+chev(false)+'<span>'+t('رجوع')+'</span></button>';
  if(!p.name)return h+'<section class="card"><p class="empty">'+t('أنشئ ملفك الطبي: معلوماتك الأساسية وأمراضك المزمنة والحساسية، لتكون في يدك عند أي زيارة أو طارئ.')+'</p><button class="btn block" data-act="startWizard">'+t('إنشاء ملفي')+'</button></section>';
  h+='<section class="card row">'+avatarHtml(64)+
     '<div class="grow"><p class="t" style="font-size:calc(19px*var(--fs,1))">'+esc(p.name)+'</p><p class="s">'+[age(p.birth),p.gender?t(p.gender):''].filter(Boolean).map(esc).join(' · ')+'</p></div>'+
     '<button class="btn soft sm" data-act="editProfile">'+t('تعديل')+'</button></section>';
  h+='<div class="grid2"><button class="btn soft sm" data-act="profPhoto">'+I.cam+'<span>'+(p.photo?t('تغيير الصورة'):t('إضافة صورة'))+'</span></button>'+
     (p.photo?'<button class="btn soft sm" data-act="profPhotoRm" style="color:var(--danger)">'+t('إزالة الصورة')+'</button>':'<span></span>')+'</div>';
  var cl=condList(p),al=algList(p);
  h+='<section class="card"><dl class="kv"><dt>'+t('فصيلة الدم')+'</dt><dd>'+(p.blood?'<span dir="ltr">'+esc(p.blood)+'</span>':t('لا أعرف'))+'</dd>'+
     '<dt>'+t('الطول')+'</dt><dd>'+(p.height?esc(p.height)+' '+t('سم'):'—')+'</dd>'+
     '<dt>'+t('الوزن')+'</dt><dd>'+(p.weight?esc(p.weight)+' '+t('كغ'):'—')+'</dd></dl></section>';
  h+='<h2 class="sec">'+t('معلومات طبية')+'</h2><section class="card"><dl class="kv">'+
     '<dt>'+t('أمراض مزمنة')+'</dt><dd>'+esc(cl.length?cl.join(sep()):(p.condNone?t('لا يوجد'):'—'))+'</dd>'+
     '<dt>'+t('حساسية')+'</dt><dd style="color:'+(al.length?'var(--danger)':'inherit')+'">'+esc(al.length?al.join(sep()):(p.algStatus==='no'?t('لا يوجد'):(p.algStatus==='unk'?t('لا أعرف'):'—')))+'</dd></dl></section>';
  if(S.meds.length){h+='<h2 class="sec">'+t('الأدوية الحالية')+'</h2><section class="card list">';S.meds.slice().sort(function(a,b){return a.name<b.name?-1:1;}).forEach(function(m){h+='<div class="row">'+thumb(m)+'<div class="grow"><p class="t">'+esc(m.name)+'</p><p class="s">'+esc(doseText(m))+' · '+esc(fmtTime(m.time))+'</p></div></div>';});h+='</section>';}
  h+='<h2 class="sec">'+t('الحساب')+'</h2><section class="card list">'+
     (hasPw()?'<button class="setrow" data-act="pwChange"><span class="ico">'+I.key+'</span><span class="grow">'+t('تغيير كلمة المرور')+'</span></button>'+
              '<button class="setrow" data-act="pwReset"><span class="ico">'+I.key+'</span><span class="grow">'+t('إعادة تعيين كلمة المرور')+'</span></button>'+
              '<button class="setrow" data-act="logout" style="color:var(--danger)"><span class="ico" style="background:var(--danger-soft);color:var(--danger)">'+I.out+'</span><span class="grow">'+t('تسجيل الخروج')+'</span></button>'
            :'<button class="setrow" data-act="pwSet"><span class="ico">'+I.key+'</span><span class="grow"><span style="display:block">'+t('تعيين كلمة مرور')+'</span><span class="s" style="display:block">'+t('لحماية بياناتك عند فتح التطبيق')+'</span></span></button>')+'</section>';
  if(p.ecName||p.ecPhone){var ph=(p.ecPhone||'').replace(/[^\d+]/g,'');h+='<h2 class="sec">'+t('للطوارئ')+'</h2><section class="card row"><div class="grow"><p class="t">'+esc(p.ecName||t('جهة الاتصال'))+(p.ecRel?' · '+esc(t(p.ecRel)):'')+'</p><p class="s"><span dir="ltr">'+esc(p.ecPhone||'')+'</span></p></div>'+(ph?'<a class="btn sm" href="tel:'+esc(ph)+'">'+I.phone+'<span>'+t('اتصال')+'</span></a>':'')+'</section>';}
  return h;
}

/* =================== SETTINGS =================== */
function vSettings(){
  var p=S.profile,st=S.settings,h='';
  h+='<section class="card"><button class="setrow" data-act="openProfile">'+avatarHtml(56)+'<span class="grow"><span class="t" style="display:block">'+esc(p.name||t('إنشاء ملفي'))+'</span><span class="s" style="display:block">'+t('الملف الشخصي')+'</span></span>'+chev(true)+'</button>'+
     '<div style="display:flex;flex-direction:column;gap:8px;margin-top:8px"><button class="btn soft sm block" data-act="profPhoto">'+I.cam+'<span>'+(S.profile.photo?t('تغيير صورة المريض'):t('إضافة صورة المريض'))+'</span></button>'+(S.profile.photo?'<button class="btn sm link block" data-act="profPhotoRm" style="color:var(--danger)">'+t('إزالة الصورة')+'</button>':'')+'</div></section>';
  h+='<h2 class="sec">'+t('الحساب')+'</h2><section class="card list">'+
     (hasPw()?'<button class="setrow" data-act="pwChange"><span class="ico">'+I.key+'</span><span class="grow">'+t('تغيير كلمة المرور')+'</span></button>'+
              '<button class="setrow" data-act="logout" style="color:var(--danger)"><span class="ico" style="background:var(--danger-soft);color:var(--danger)">'+I.out+'</span><span class="grow">'+t('تسجيل الخروج')+'</span></button>'
            :'<button class="setrow" data-act="pwSet"><span class="ico">'+I.key+'</span><span class="grow"><span style="display:block">'+t('تعيين كلمة مرور')+'</span><span class="s" style="display:block">'+t('لحماية بياناتك عند فتح التطبيق')+'</span></span></button>'+
              '<button class="setrow" data-act="logout" style="color:var(--danger)"><span class="ico" style="background:var(--danger-soft);color:var(--danger)">'+I.out+'</span><span class="grow">'+t('تسجيل الخروج')+'</span></button>')+'</section>';
  h+='<h2 class="sec">'+t('اللغة')+'</h2><section class="card"><div class="seg" role="group">'+Object.keys(LANGS).map(function(l){return '<button data-lang="'+l+'" aria-pressed="'+(lang===l)+'" lang="'+l+'">'+LANGS[l].name+'</button>';}).join('')+'</div></section>';
  h+='<h2 class="sec">'+t('المظهر')+'</h2><section class="card"><div class="seg" role="group"><button data-theme-set="light" aria-pressed="'+(st.theme!=='dark')+'">'+t('فاتح')+'</button><button data-theme-set="dark" aria-pressed="'+(st.theme==='dark')+'">'+t('داكن')+'</button></div></section>';
  var cfs=st.fs>1?1.2:(st.fs<1?0.9:1);
  h+='<h2 class="sec">'+t('حجم الكتابة')+'</h2><section class="card"><div class="fsrow" role="group" aria-label="'+t('حجم الكتابة')+'">'+
     [[0.9,'صغير'],[1,'متوسط'],[1.2,'كبير']].map(function(o){return '<button type="button" data-fs="'+o[0]+'" aria-pressed="'+(cfs===o[0])+'">'+t(o[1])+'</button>';}).join('')+'</div></section>';
  h+='<h2 class="sec">'+t('التنبيهات')+'</h2><section class="card">';
  if(window.Android){
    h+='<p class="t" style="margin-bottom:10px">'+t('شكل التنبيه')+'</p><div class="seg" role="group"><button data-alarm="1" aria-pressed="'+(!!st.alarm)+'">'+t('منبّه')+'</button><button data-alarm="0" aria-pressed="'+(!st.alarm)+'">'+t('إشعار عادي')+'</button></div>'+
       '<p class="s" style="margin:8px 0 0;line-height:1.7">'+(st.alarm?t('يظهر على كامل الشاشة حتى والهاتف مقفل، بصوت منبّه مرتفع يستمر حتى تضغط أخذته أو تأجيل أو إيقاف.'):t('إشعار عادي في أعلى الشاشة بصوت الإشعارات.'))+'</p>';
    var ready='ok';try{if(nativeOk('alarmReady'))ready=window.Android.alarmReady();}catch(e){}
    if(st.alarm&&ready!=='ok')h+='<div style="margin-top:10px;background:var(--warn-bg);color:var(--warn);border-radius:12px;padding:10px 12px;font-size:calc(14px*var(--fs,1));line-height:1.7">'+(ready==='fullscreen'?t('هاتفك يحتاج إذنك لعرض المنبّه على كامل الشاشة.'):t('هاتفك يحتاج إذنك ليرنّ المنبّه في الدقيقة نفسها دون تأخير.'))+'<button class="btn sm block" style="margin-top:8px" data-act="alarmPerm" data-id="'+ready+'">'+t('اسمح الآن')+'</button></div>';
    h+='<button class="btn soft block" style="margin-top:12px" data-act="testAlarm">'+I.clock+'<span>'+t('جرّب المنبّه (يرنّ بعد 10 ثوانٍ)')+'</span></button><hr style="border:0;border-top:1px solid var(--line);margin:14px 0">';
  }
  h+='<p class="t" style="margin-bottom:10px">'+t('مدة التأجيل من التنبيه')+'</p><div class="chips">'+[5,10,15,30].map(function(n){return '<button class="chip" data-snz="'+n+'" aria-pressed="'+(+st.snooze===n)+'">'+t('{0} دقيقة',n)+'</button>';}).join('')+'</div></section>';
  h+='<h2 class="sec">'+t('البيانات')+'</h2><section class="card list">'+
     '<button class="setrow" data-act="backup"><span class="ico">'+I.db+'</span><span class="grow">'+t('نسخ احتياطي لبياناتك')+'</span></button>'+
     '<button class="setrow" data-act="restore"><span class="ico">'+I.hist+'</span><span class="grow">'+t('استعادة نسخة احتياطية')+'</span></button>'+
     '<button class="setrow" data-act="wipe" style="color:var(--danger)"><span class="ico" style="background:var(--danger-soft);color:var(--danger)">'+I.trash+'</span><span class="grow">'+t('مسح كل البيانات')+'</span></button></section>';
  h+='<h2 class="sec">'+t('حول التطبيق')+'</h2><section class="card"><p class="t">Health</p><p class="s">'+t('الإصدار {0}',VERSION)+' · '+t('بياناتك محفوظة على جهازك فقط.')+'</p></section>';
  return h;
}

/* =================== shell =================== */
var TABS=[['today','اليوم',I.sun],['lara','لارا',I.lara],['meds','أدويتي',I.pill],['appts','المواعيد',I.cal],['history','السجل',I.hist],['report','التقرير',I.report],['settings','الإعدادات',I.gear]];
var SUBT={lara:'مساعدتك الذكية',meds:'الأدوية والقياسات',appts:'مواعيد الأطباء والتحاليل والفحوص',history:'كل يوم: الجرعات والقياسات',report:'ملخص الالتزام والقياسات',settings:'اللغة والمظهر والتنبيهات'};
function applyLang(){
  lang=S.settings.lang&&LANGS[S.settings.lang]?S.settings.lang:'ar';HLANG=lang;
  var de=document.documentElement;de.lang=lang;de.dir=LANGS[lang].dir;
  de.setAttribute('data-theme',S.settings.theme==='dark'?'dark':'light');
  var fsv=S.settings.fs>1?1.2:(S.settings.fs<1?0.9:1);de.style.setProperty('--fs',String(fsv));
  document.getElementById('tabsIn').innerHTML=TABS.map(function(x){return '<button data-tab="'+x[0]+'" aria-label="'+t(x[1])+'">'+x[2]+'<span aria-hidden="true">'+t('tab_'+x[0])+'</span></button>';}).join('');
  document.getElementById('tabs').setAttribute('aria-label',t('القائمة الرئيسية'));
}
var navStack=[],navLast=null,navBack=false;
function navKey(){return JSON.stringify([tab,medSeg,sub]);}
function navTrack(){var k=navKey();if(navLast&&navLast!==k&&!navBack){navStack.push(navLast);if(navStack.length>30)navStack.shift();}navBack=false;navLast=k;}
window.appBack=function(){
  try{
    if(dlg&&(dlg.open||dlg.hasAttribute('open'))){closeDlg();return 'ok';}
    var w=document.getElementById('wiz');
    if(w){var wb=w.querySelector('[data-w="back"],[data-w="close"]');if(wb){wb.click();return 'ok';}return 'exit';}
    var lk=document.getElementById('lock');
    if(lk&&locked){var lb=lk.querySelector('[data-lk="back"]');if(lb){lb.click();return 'ok';}return 'exit';}
    if(navStack.length){var st=JSON.parse(navStack.pop());tab=st[0];medSeg=st[1];sub=st[2];navBack=true;render();window.scrollTo(0,0);return 'ok';}
    if(sub||tab!=='today'){tab='today';sub=null;navBack=true;render();window.scrollTo(0,0);return 'ok';}
  }catch(e){}
  return 'exit';
};
function render(){
  navTrack();
  var v=document.getElementById('view'),now=new Date(),p=S.profile;
  v.innerHTML=sub==='bot'?vBot():sub==='profile'?vProfile():({today:vToday,lara:vLara,meds:vMeds,appts:vAppts,history:vHistory,report:vReport,settings:vSettings})[tab]();
  var title=sub==='bot'?t('المساعد الصحي'):sub==='profile'?t('ملفي'):(tab==='today'?greeting()+(p.name?' '+p.name.split(' ')[0]:''):t(TABS.filter(function(x){return x[0]===tab;})[0][1]));
  document.getElementById('title').textContent=title;
  var fab=document.getElementById('botFab');
  if(tab==='today'&&!sub&&(S.meds.length||S.vitals.length||S.appts.length)){
    if(!fab){fab=document.createElement('button');fab.id='botFab';fab.type='button';fab.className='botfab';fab.setAttribute('data-act','botPop');document.body.appendChild(fab);}
    var bm=botTodayMsgs(),nw=bm.filter(function(m){return m.l==='warn'||m.l==='danger';}).length;
    fab.setAttribute('aria-label',t('رسائل المساعد'));
    fab.innerHTML=I.bot+(nw?'<span class="fbadge'+(bm.some(function(m){return m.l==='danger';})?' red':'')+'">'+nw+'</span>':'');
  }else if(fab)fab.remove();
  document.getElementById('subtitle').textContent=sub==='bot'?t('يشرح تقريرك: {0}',repSel().label):sub==='profile'?t('ملفك الطبي'):(tab==='today'?fmtDateObj(now,{weekday:'long',day:'numeric',month:'long',year:'numeric'}):t(SUBT[tab]));
  document.querySelectorAll('#tabsIn button').forEach(function(b){if(b.dataset.tab===tab&&!sub)b.setAttribute('aria-current','page');else b.removeAttribute('aria-current');});
}
function go(x){tab=x;sub=null;render();window.scrollTo(0,0);}

/* =================== dialogs =================== */
var dlg=document.getElementById('dlg'),form=document.getElementById('dlgForm'),onSubmit=null;
function openDlg(){if(dlg.showModal){if(!dlg.open)dlg.showModal();}else dlg.setAttribute('open','');}
function closeDlg(){try{dlg.close();}catch(x){dlg.removeAttribute('open');}}
function openForm(html,cb,okLabel){form.innerHTML=html+'<div class="actions"><button class="btn" type="submit">'+(okLabel||t('حفظ'))+'</button><button class="btn soft" type="button" data-close="1">'+t('إلغاء')+'</button></div>';onSubmit=cb;openDlg();form.scrollTop=0;}
form.addEventListener('submit',function(e){
  e.preventDefault();
  var bad=form.querySelector(':invalid');if(bad){bad.focus();toast(t('أكمل الحقول المطلوبة'));return;}
  if(onSubmit&&onSubmit(form)===false)return;
  save();closeDlg();render();
});
form.addEventListener('click',function(e){if(e.target.closest('[data-close]'))closeDlg();});
function ask(msg,yes,okLabel){form.innerHTML='<h3>'+esc(msg)+'</h3><div class="actions"><button class="btn danger" type="submit">'+(okLabel||t('حذف'))+'</button><button class="btn soft" type="button" data-close="1">'+t('إلغاء')+'</button></div>';onSubmit=function(){yes();};openDlg();}
function val(f,n){var el=f.elements[n];return el?String(el.value).trim():'';}
function formOptions(sel){return Object.keys(FORMS).map(function(k){return '<option value="'+k+'"'+(k===sel?' selected':'')+'>'+t(FORMS[k].name)+'</option>';}).join('');}
function unitOptions(sel){return UNITS.map(function(u){return '<option value="'+u+'"'+(u===(sel||'ملغ')?' selected':'')+'>'+(u==='٪'?'%':t(u))+'</option>';}).join('');}

/* photo */
var photoCb=null;
function pickPhoto(cb){photoCb=cb;if(nativeOk('pickPhoto')){try{window.Android.pickPhoto();return;}catch(e){}}var fi=document.getElementById('fileIn');fi.value='';fi.click();}
window.onNativePhoto=function(u){if(photoCb&&u)photoCb(u);};
document.getElementById('fileIn').addEventListener('change',function(){
  var f=this.files&&this.files[0];if(!f)return;var r=new FileReader();
  r.onload=function(){var img=new Image();img.onload=function(){var max=480,w=img.width,hh=img.height,s=Math.min(1,max/Math.max(w,hh));var c=document.createElement('canvas');c.width=Math.round(w*s);c.height=Math.round(hh*s);c.getContext('2d').drawImage(img,0,0,c.width,c.height);try{if(photoCb)photoCb(c.toDataURL('image/jpeg',0.75));}catch(e){toast(t('تعذّر قراءة الصورة'));}};img.onerror=function(){toast(t('تعذّر قراءة الصورة'));};img.src=r.result;};
  r.readAsDataURL(f);
});
function medFormHtml(m,isEdit){
  m=m||{};
  return '<h3>'+(isEdit?t('تعديل الدواء'):t('إضافة دواء'))+'</h3>'+
    '<div class="photo"><span class="thumb" id="ph">'+(m.photo?'<img alt="'+t('صورة الدواء')+'" src="'+esc(m.photo)+'">':I.cam)+'</span><div class="grow" style="display:flex;flex-direction:column;gap:6px"><button class="btn soft sm" type="button" data-act="photo">'+(m.photo?t('تغيير الصورة'):t('إضافة صورة الدواء'))+'</button>'+(m.photo?'<button class="btn sm link" type="button" data-act="rmPhoto" style="color:var(--danger)">'+t('إزالة الصورة')+'</button>':'')+'</div></div>'+
    '<input type="hidden" name="photo" value="'+esc(m.photo||'')+'">'+
    '<label class="l">'+t('اسم الدواء')+'<input name="name" required value="'+esc(m.name||'')+'"></label>'+
    '<label class="l">'+t('نوع الدواء')+'<select name="form">'+formOptions(m.form||'tablet')+'</select></label>'+
    '<div class="three"><label class="l">'+t('الجرعة (التركيز)')+'<input name="amount" inputmode="decimal" placeholder="'+t('مثلاً 500')+'" value="'+esc(m.amount||'')+'"></label><label class="l">'+t('الوحدة')+'<select name="unit">'+unitOptions(m.unit)+'</select></label></div>'+
    '<div class="two"><label class="l"><span id="qtyLbl">'+t('العدد في كل مرة ({0})',t('u_'+formOf(m.form?m:{form:'tablet'}).unit))+'</span><input name="qty" inputmode="decimal" required value="'+esc(m.qty||1)+'"></label>'+
    '<label class="l">'+t('الوقت')+'<input name="time" type="time" required value="'+esc(m.time||'08:00')+'"></label></div>'+
    '<label class="l">'+t('تعليمات')+'<input name="note" placeholder="'+t('مثلاً: بعد الأكل')+'" value="'+esc(m.note||'')+'"></label>'+
    (isEdit?'<button class="btn sm link" type="button" data-act="delMedIn" data-id="'+m.id+'" style="color:var(--danger)">'+I.trash+'<span>'+t('حذف هذا الدواء')+'</span></button>':'');
}
function readMed(f){return {name:val(f,'name'),form:val(f,'form'),amount:toLatinDigits(val(f,'amount')),unit:val(f,'unit'),qty:toLatinDigits(val(f,'qty'))||'1',time:val(f,'time'),note:val(f,'note'),photo:val(f,'photo')};}
form.addEventListener('change',function(e){
  if(e.target.name==='kind'){var dk=e.target.value==='doctor',nl=form.querySelector('#aNameLbl'),sp=form.querySelector('#aSpec'),di=form.elements.doctor;
    if(nl)nl.textContent=dk?t('اسم الطبيب'):t('اسم الفحص أو المختبر (اختياري)');if(sp)sp.style.display=dk?'':'none';if(di)di.required=dk;}
  if(e.target.name==='form'){var l=form.querySelector('#qtyLbl');if(l)l.textContent=t('العدد في كل مرة ({0})',t('u_'+(FORMS[e.target.value]||FORMS.other).unit));var u=form.elements.unit;if(u&&e.target.value==='syrup'&&!form.elements.amount.value)u.value='مل';}
});
function setPhoto(url){var hid=form.elements.photo;if(!hid)return;hid.value=url||'';var ph=form.querySelector('#ph');if(ph)ph.innerHTML=url?'<img alt="" src="'+url+'">':I.cam;var b=form.querySelector('[data-act="photo"]');if(b)b.textContent=url?t('تغيير الصورة'):t('إضافة صورة الدواء');}
function setRowPhoto(r,u){
  r.querySelector('[name="g_photo"]').value=u||'';
  r.querySelector('.rph').innerHTML=u?'<img alt="'+t('صورة الدواء')+'" src="'+esc(u)+'">':I.cam;
  r.querySelector('[data-act="rowPhoto"]').textContent=u?t('تغيير الصورة'):t('إضافة صورة الدواء');
  r.querySelector('[data-act="rowPhotoRm"]').style.display=u?'':'none';
}
function groupRow(i){
  return '<div class="mrow"><div class="row"><p class="t">'+t('الدواء {0}',i+1)+'</p>'+(i?'<button class="icon-btn" type="button" aria-label="'+t('إزالة هذا الدواء')+'" data-act="rmRow">'+I.trash+'</button>':'')+'</div>'+
    '<div class="photo"><span class="thumb rph">'+I.cam+'</span><input type="hidden" name="g_photo" value=""><div class="grow" style="display:flex;flex-direction:column;gap:6px"><button class="btn soft sm" type="button" data-act="rowPhoto">'+t('إضافة صورة الدواء')+'</button><button class="btn sm link" type="button" data-act="rowPhotoRm" style="color:var(--danger);display:none">'+t('إزالة الصورة')+'</button></div></div>'+
    '<label class="l">'+t('الاسم')+'<input name="g_name" required></label>'+
    '<div class="two"><label class="l">'+t('النوع')+'<select name="g_form">'+formOptions('tablet')+'</select></label><label class="l">'+t('العدد')+'<input name="g_qty" inputmode="decimal" value="1" required></label></div>'+
    '<div class="three"><label class="l">'+t('الجرعة')+'<input name="g_amount" inputmode="decimal" placeholder="'+t('مثلاً 500')+'"></label><label class="l">'+t('الوحدة')+'<select name="g_unit">'+unitOptions()+'</select></label></div></div>';
}

/* =================== dose actions =================== */
function medById(id){return S.meds.filter(function(q){return q.id===id;})[0];}
var fromNative=false;
function doseAction(kind,ids,min,at,day,until){
  if(!fromNative&&dlg.open)closeDlg();
  day=day||todayKey();at=at||Date.now();
  if(!S.taken[day])S.taken[day]={};
  ['skip','snz'].forEach(function(k){if(!S[k][day])S[k][day]={};});
  var tk=S.taken[day],sk=S.skip[day],sz=S.snz[day],touched={};
  ids.forEach(function(id){
    var m=medById(id);if(m)(touched['slot-'+m.time]=touched['slot-'+m.time]||[]).push(id);
    var z=sz[id]||{};
    if(kind==='take'){tk[id]=at;delete sk[id];if(z.until){z.until=0;sz[id]=z;}}
    else if(kind==='skip'){sk[id]=at;delete tk[id];if(z.until){z.until=0;sz[id]=z;}}
    else if(kind==='snooze'){z.n=(z.n||0)+1;z.until=until||(at+(min||10)*60000);sz[id]=z;}
    else if(kind==='unsnooze'){z.until=0;sz[id]=z;}
    else if(kind==='undo'){delete tk[id];delete sk[id];}
    var e={ts:at,day:day,k:kind,id:id,name:m?m.name:''};if(kind==='snooze')e.until=z.until;log(e);
  });
  if(window.Android&&!fromNative){
    try{Object.keys(touched).forEach(function(sl){
      if(kind==='snooze'){window.Android.snooze(sl,sz[touched[sl][0]].until,touched[sl].join(','));}
      else{window.Android.cancelSnooze(sl);if(kind!=='undo'&&kind!=='unsnooze')window.Android.dismiss(sl);}
    });}catch(e){}
  }
  save();render();
  if(!fromNative){var msg={take:t('تم تأكيد أخذ الدواء'),skip:t('أوقفت التنبيه لهذه الجرعة'),snooze:t('سأذكّرك بعد {0} دقيقة',min||10),unsnooze:t('أوقفت التأجيل'),undo:t('تم التراجع')}[kind];if(msg)toast(msg);}
}
window.onNativeEvents=function(){
  laraApplyEvents();
  if(tab==='settings'&&!sub)setTimeout(render,300);
  try{
    if(!nativeOk('pullEvents'))return;
    var ev=JSON.parse(window.Android.pullEvents()||'[]');
    if(!ev.length){render();return;}
    fromNative=true;
    ev.forEach(function(e){var ids=(e.ids||[]).filter(function(x){return String(x).indexOf('test-')!==0;});if(ids.length)doseAction(e.a,ids,null,e.at,e.day,e.until);});
    fromNative=false;render();
  }catch(e){fromNative=false;}
};

/* =================== questionnaire =================== */
var W=null,STEPS=['name','basic','cond','alg','body','ec','done'];
function startWizard(isEdit){
  var p=S.profile||{};
  W={i:isEdit?1:0,edit:!!isEdit,d:JSON.parse(JSON.stringify(p))};
  if(!W.d.cond)W.d.cond=[];if(!W.d.alg)W.d.alg=[];
  if(W.d.conditions&&!W.d.condOther&&!W.d.cond.length)W.d.condOther=W.d.conditions;
  if(W.d.allergies&&!W.d.algOther&&!W.d.alg.length){W.d.algOther=W.d.allergies;W.d.algStatus='yes';}
  renderWizard();
}
function opt(group,v,label,on,subl){return '<button type="button" class="opt" data-w="'+group+'" data-v="'+esc(v)+'" aria-pressed="'+(!!on)+'">'+(subl?'<span>'+label+'<small>'+subl+'</small></span>':label)+'</button>';}
function wizBody(){
  var d=W.d,st=STEPS[W.i],h='';
  if(st==='name'){
    h+='<div class="seg" role="group">'+Object.keys(LANGS).map(function(l){return '<button type="button" data-w="lang" data-v="'+l+'" aria-pressed="'+(lang===l)+'" lang="'+l+'">'+LANGS[l].name+'</button>';}).join('')+'</div>';
    h+='<h2>'+t('أهلاً بك في Health')+'</h2><p class="lead">'+t('سنسألك بعض الأسئلة القصيرة عن صحتك، لنجهّز ملفك الطبي ونساعدك في متابعة أدويتك وقياساتك. معلوماتك تبقى على جهازك.')+'</p>'+
       '<div class="q"><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('ما اسمك؟')+'<input id="w_name" autocomplete="name" placeholder="'+t('اكتب اسمك')+'" value="'+esc(d.name||'')+'"></label></div>';
  }else if(st==='basic'){
    h+='<h2>'+t('معلومات أساسية')+'</h2><div class="q"><p>'+t('هل أنت ذكر أم أنثى؟')+'</p><div class="opts">'+GENDERS.map(function(g){return opt('gender',g,t(g),d.gender===g);}).join('')+'</div></div>'+
       '<div class="q"><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('ما تاريخ ميلادك؟')+'<input id="w_birth" type="date" value="'+esc(d.birth||'')+'"></label><p class="hint">'+t('نستخدمه لحساب عمرك فقط.')+'</p></div>';
  }else if(st==='cond'){
    h+='<h2>'+t('هل لديك أمراض مزمنة؟')+'</h2><p class="lead">'+t('اختر كل ما ينطبق عليك. المرض المزمن هو الذي يستمر طويلاً ويحتاج متابعة أو دواءً دائماً.')+'</p>'+
       '<div class="q"><div class="opts">'+opt('condNone','1',t('لا، ليس لدي أي مرض مزمن'),d.condNone)+'</div></div>'+
       '<div class="q"><p>'+t('أو اختر من القائمة:')+'</p><div class="opts">'+COND.map(function(c){return opt('cond',c[0],t(c[1]),d.cond.indexOf(c[0])>=0);}).join('')+'</div></div>';
    if(d.cond.indexOf('diabetes')>=0)h+='<div class="q"><p>'+t('ما نوع السكري لديك؟')+'</p><div class="opts col">'+DTYPE.map(function(x){return opt('dtype',x[0],t(x[1]),d.dtype===x[0],x[2]?t(x[2]):'');}).join('')+'</div></div>';
    h+='<div class="q"><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('مرض آخر غير موجود في القائمة؟')+'<input id="w_condOther" placeholder="'+t('اكتب اسم المرض، أو اتركه فارغاً')+'" value="'+esc(d.condOther||'')+'"></label></div>';
  }else if(st==='alg'){
    h+='<h2>'+t('هل لديك حساسية؟')+'</h2><p class="lead">'+t('الحساسية هي أن يسبب لك دواء أو طعام معين طفحاً أو حكة أو ضيقاً في التنفس أو تورماً.')+'</p>'+
       '<div class="q"><div class="opts">'+opt('algStatus','yes',t('نعم'),d.algStatus==='yes')+opt('algStatus','no',t('لا'),d.algStatus==='no')+opt('algStatus','unk',t('لا أعرف'),d.algStatus==='unk')+'</div></div>';
    if(d.algStatus==='yes')h+='<div class="q"><p>'+t('من ماذا؟ اختر كل ما ينطبق:')+'</p><div class="opts">'+ALG.map(function(c){return opt('alg',c[0],t(c[1]),d.alg.indexOf(c[0])>=0);}).join('')+'</div></div>'+
       '<div class="q"><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('شيء آخر؟')+'<input id="w_algOther" placeholder="'+t('مثلاً: دواء معين، أو نوع من الطعام')+'" value="'+esc(d.algOther||'')+'"></label></div>';
  }else if(st==='body'){
    h+='<h2>'+t('الطول والوزن وفصيلة الدم')+'</h2><p class="lead">'+t('إن كنت لا تعرف شيئاً منها فاتركه فارغاً، يمكنك إضافته لاحقاً.')+'</p>'+
       '<div class="two"><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('الطول بالسنتيمتر')+'<input id="w_height" inputmode="decimal" placeholder="'+t('مثلاً 170')+'" value="'+esc(d.height||'')+'"></label><label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('الوزن بالكيلوغرام')+'<input id="w_weight" inputmode="decimal" placeholder="'+t('مثلاً 70')+'" value="'+esc(d.weight||'')+'"></label></div>'+
       '<div class="q"><p>'+t('فصيلة الدم')+'</p><p class="hint">'+t('تجدها في نتيجة تحليل دم سابق أو في بطاقة التبرع بالدم.')+'</p><div class="opts">'+BLOOD.slice(1).map(function(b){return opt('blood',b,'<span dir="ltr">'+b+'</span>',d.blood===b);}).join('')+opt('blood','',t('لا أعرف'),!d.blood)+'</div></div>';
  }else if(st==='ec'){
    h+='<h2>'+t('شخص نتصل به عند الطوارئ')+'</h2><p class="lead">'+t('قريب أو صديق يمكن الاتصال به إذا احتجت مساعدة. هذه الخطوة اختيارية.')+'</p>'+
       '<label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('اسمه')+'<input id="w_ecName" placeholder="'+t('مثلاً: أخي أحمد')+'" value="'+esc(d.ecName||'')+'"></label>'+
       '<div class="q"><p>'+t('صلة القرابة')+'</p><div class="opts">'+RELS.map(function(x){return opt('ecRel',x,t(x),d.ecRel===x);}).join('')+'</div></div>'+
       '<label class="l" style="font-size:calc(16px*var(--fs,1))">'+t('رقم هاتفه مع رمز الدولة')+'<input id="w_ecPhone" type="tel" dir="ltr" placeholder="+253 77 00 00 00" value="'+esc(d.ecPhone||'')+'"></label>';
  }else{
    var cl=condList(d),al=algList(d);
    h+='<h2>'+(W.edit?t('راجع معلوماتك'):t('تم تجهيز ملفك'))+'</h2><p class="lead">'+t('هذا ملخص ما أدخلته. يمكنك تعديله في أي وقت من «ملفي».')+'</p>'+
       '<section class="card"><dl class="kv"><dt>'+t('الاسم')+'</dt><dd>'+esc(d.name||'—')+'</dd><dt>'+t('أمراض مزمنة')+'</dt><dd>'+esc(cl.length?cl.join(sep()):(d.condNone?t('لا يوجد'):'—'))+'</dd>'+
       '<dt>'+t('حساسية')+'</dt><dd>'+esc(d.algStatus==='no'?t('لا يوجد'):(d.algStatus==='unk'?t('لا أعرف'):(al.length?al.join(sep()):'—')))+'</dd><dt>'+t('فصيلة الدم')+'</dt><dd>'+(d.blood?'<span dir="ltr">'+esc(d.blood)+'</span>':t('لا أعرف'))+'</dd></dl></section>';
    if(!W.edit)h+='<p class="lead">'+t('الخطوة التالية: أضف أدويتك ليذكّرك التطبيق بمواعيدها.')+'</p>';
  }
  return h;
}
function renderWizard(){
  var el=document.getElementById('wiz');
  if(!W){if(el)el.remove();return;}
  if(!el){el=document.createElement('div');el.id='wiz';el.className='wiz';el.setAttribute('role','dialog');el.setAttribute('aria-modal','true');document.body.appendChild(el);}
  var st=STEPS[W.i],last=st==='done',first=W.i===0||(W.edit&&W.i===1),total=STEPS.length-1,pct=Math.round(W.i/total*100),skip=(st==='body'||st==='ec');
  el.innerHTML='<div class="in"><div class="top">'+(first?(W.edit?'<button class="icon-btn" type="button" aria-label="'+t('إغلاق')+'" data-w="close">✕</button>':''):'<button class="icon-btn" type="button" aria-label="'+t('رجوع')+'" data-w="back">'+chev(false)+'</button>')+
    '<div class="prog" aria-hidden="true"><div style="width:'+pct+'%"></div></div><span class="s" style="margin:0;white-space:nowrap">'+t('{0} من {1}',Math.min(W.i+1,total),total)+'</span></div>'+wizBody()+
    '<div class="foot">'+(last?'<button class="btn" type="button" data-w="finish">'+(W.edit?t('حفظ'):t('ابدأ'))+'</button>'+(W.edit?'':'<button class="btn soft" type="button" data-w="finishMed">'+t('أضف أول دواء')+'</button>'):'<button class="btn" type="button" data-w="next">'+t('التالي')+'</button>'+(skip?'<button class="btn soft" type="button" data-w="next" data-skip="1">'+t('تخطَّ')+'</button>':''))+'</div></div>';
  el.scrollTop=0;
}
function readWizInputs(){var el=document.getElementById('wiz');if(!el)return;el.querySelectorAll('input[id^="w_"]').forEach(function(i){var k=i.id.slice(2);W.d[k]=(k==='height'||k==='weight')?toLatinDigits(i.value.trim()):i.value.trim();});}
function wizValid(){
  var st=STEPS[W.i],d=W.d;
  if(st==='name'&&!d.name){toast(t('اكتب اسمك أولاً'));return false;}
  if(st==='cond'&&!d.condNone&&!d.cond.length&&!d.condOther){toast(t('اختر مرضاً أو «لا، ليس لدي»'));return false;}
  if(st==='cond'&&d.cond.indexOf('diabetes')>=0&&!d.dtype){toast(t('اختر نوع السكري'));return false;}
  if(st==='alg'&&!d.algStatus){toast(t('اختر نعم أو لا أو لا أعرف'));return false;}
  if(st==='alg'&&d.algStatus==='yes'&&!d.alg.length&&!d.algOther){toast(t('اختر نوع الحساسية أو اكتبه'));return false;}
  return true;
}
function finishWizard(thenMed){
  readWizInputs();var d=W.d;
  if(d.algStatus!=='yes'){d.alg=[];d.algOther='';}
  if(d.cond.indexOf('diabetes')<0)delete d.dtype;
  delete d.conditions;delete d.allergies;d.done=true;S.profile=d;
  if(d.cond.indexOf('diabetes')>=0)vType='sugar';else if(d.cond.indexOf('bp')>=0)vType='bp';
  log({k:'profile'});W=null;save();renderWizard();
  if(thenMed){tab='meds';medSeg='meds';sub=null;render();ACT.addMed();}else{render();toast(t('تم حفظ ملفك'));}
}
document.addEventListener('click',function(e){
  var b=e.target.closest('[data-w]');if(!b||!W)return;
  var g=b.dataset.w,v=b.dataset.v,d=W.d;
  readWizInputs();
  if(g==='next'){if(!b.dataset.skip&&!wizValid())return;W.i++;return renderWizard();}
  if(g==='back'){W.i=Math.max(0,W.i-1);return renderWizard();}
  if(g==='close'){W=null;return renderWizard();}
  if(g==='finish')return finishWizard(false);
  if(g==='finishMed')return finishWizard(true);
  if(g==='lang'){S.settings.lang=v;applyLang();save();render();return renderWizard();}
  if(g==='cond'){var ix=d.cond.indexOf(v);if(ix>=0)d.cond.splice(ix,1);else{d.cond.push(v);d.condNone=false;}}
  else if(g==='condNone'){d.condNone=!d.condNone;if(d.condNone){d.cond=[];d.condOther='';delete d.dtype;}}
  else if(g==='alg'){var j=d.alg.indexOf(v);if(j>=0)d.alg.splice(j,1);else d.alg.push(v);}
  else d[g]=(d[g]===v&&g!=='blood')?'':v;
  renderWizard();
},true);

/* =================== actions =================== */
var ACT={
  addMed:function(){openForm(medFormHtml(null,false),function(f){var m=readMed(f);m.id=uid();m.created=Date.now();S.meds.push(m);log({k:'medAdd',name:m.name});toast(t('تمت إضافة الدواء'));});},
  editMed:function(id){var m=medById(id);if(!m)return;openForm(medFormHtml(m,true),function(f){var n=readMed(f);Object.keys(n).forEach(function(k){m[k]=n[k];});log({k:'medEdit',name:m.name});toast(t('تم حفظ التعديل'));});},
  addGroup:function(){
    openForm('<h3>'+t('عدة أدوية في وقت واحد')+'</h3><label class="l">'+t('الوقت')+'<input name="time" type="time" required value="08:00"></label><label class="l">'+t('تعليمات للجميع')+'<input name="note" placeholder="'+t('مثلاً: بعد الفطور')+'"></label>'+
      '<div id="rows" style="display:flex;flex-direction:column;gap:10px">'+groupRow(0)+groupRow(1)+'</div><button class="btn ghost" type="button" data-act="addRow">'+I.plus+'<span>'+t('دواء آخر')+'</span></button>',
      function(f){
        var time=val(f,'time'),note=val(f,'note'),now=Date.now(),n=0;
        f.querySelectorAll('.mrow').forEach(function(r){var q=function(s){return String(r.querySelector('[name="'+s+'"]').value).trim();};if(!q('g_name'))return;
          S.meds.push({id:uid(),created:now,name:q('g_name'),form:q('g_form'),qty:toLatinDigits(q('g_qty'))||'1',amount:toLatinDigits(q('g_amount')),unit:q('g_unit'),time:time,note:note,photo:q('g_photo')});log({k:'medAdd',name:q('g_name')});n++;});
        toast(t('تمت إضافة {0} أدوية',n));
      },t('حفظ الأدوية'));
  },
  addRow:function(){var rows=form.querySelector('#rows');rows.insertAdjacentHTML('beforeend',groupRow(rows.children.length));rows.lastElementChild.querySelector('input').focus();},
  rowPhoto:function(_,b){var r=b.closest('.mrow');if(!r)return;pickPhoto(function(u){setRowPhoto(r,u);});},
  rowPhotoRm:function(_,b){var r=b.closest('.mrow');if(r)setRowPhoto(r,'');},
  rmRow:function(_,b){var r=b.closest('.mrow');if(r)r.remove();form.querySelectorAll('.mrow').forEach(function(x,i){x.querySelector('.t').textContent=t('الدواء {0}',i+1);});},
  photo:function(){pickPhoto(setPhoto);},
  rmPhoto:function(_,b){setPhoto('');if(b)b.remove();},
  delMedIn:function(id){ask(t('حذف هذا الدواء؟'),function(){var m=medById(id);S.meds=S.meds.filter(function(x){return x.id!==id;});if(m)log({k:'medDel',name:m.name});});},
  doTake:function(ids){doseAction('take',ids.split(','));},
  doSkip:function(ids){doseAction('skip',ids.split(','));},
  doUnsnooze:function(ids){doseAction('unsnooze',ids.split(','));},
  doUndo:function(id){doseAction('undo',[id]);},
  snoozeMenu:function(ids){
    form.innerHTML='<h3>'+t('تأجيل التذكير')+'</h3><p class="s" style="margin:0">'+t('سيذكّرك التطبيق مرة أخرى بعد:')+'</p><div class="grid2">'+
      [10,30,60,120].map(function(n){return '<button class="btn soft" type="button" data-act="doSnooze" data-id="'+ids+'" data-min="'+n+'">'+(n<60?t('{0} دقيقة',n):(n===60?t('ساعة'):t('ساعتين')))+'</button>';}).join('')+
      '</div><div class="actions"><button class="btn soft" type="button" data-close="1">'+t('إلغاء')+'</button></div>';
    onSubmit=null;openDlg();
  },
  doSnooze:function(ids,b){closeDlg();doseAction('snooze',ids.split(','),+b.dataset.min||10);},
  doseMenu:function(id){
    var x=dayStatus(todayKey()).filter(function(r){return r.m.id===id;})[0],m=medById(id);if(!m)return;
    var st=x?x.st:'upcoming',b='';
    if(st==='taken'||st==='skipped')b+='<button class="btn soft" type="button" data-act="doUndo" data-id="'+id+'">'+t('تراجع: لم آخذه بعد')+'</button>';
    else{
      b+='<button class="btn" type="button" data-act="doTake" data-id="'+id+'">'+I.check+'<span>'+t('تأكيد: أخذته')+'</span></button>';
      b+=st==='snoozed'?'<button class="btn soft" type="button" data-act="doUnsnooze" data-id="'+id+'">'+t('إيقاف التأجيل')+'</button>':'<button class="btn soft" type="button" data-act="snoozeMenu" data-id="'+id+'">'+I.clock+'<span>'+t('تأجيل التذكير')+'</span></button>';
      b+='<button class="btn soft" type="button" data-act="doSkip" data-id="'+id+'" style="color:var(--danger)">'+t('إيقاف التنبيه لهذه الجرعة')+'</button>';
    }
    b+='<button class="btn soft" type="button" data-act="editMed" data-id="'+id+'">'+I.edit+'<span>'+t('تعديل الدواء')+'</span></button>';
    form.innerHTML='<div class="row">'+thumb(m,true)+'<div class="grow"><h3 style="margin:0">'+esc(m.name)+'</h3><p class="s">'+esc(fmtTime(m.time))+' · '+esc(doseText(m))+'</p>'+(x?statusPill(x):'')+'</div></div><div style="display:flex;flex-direction:column;gap:8px">'+b+'</div><div class="actions"><button class="btn soft" type="button" data-close="1">'+t('إغلاق')+'</button></div>';
    onSubmit=null;openDlg();
  },
  addAppt:function(){
    openForm('<h3>'+t('موعد جديد')+'</h3><label class="l">'+t('نوع الموعد')+'<select name="kind">'+AKINDS.map(function(k){return '<option value="'+k[0]+'">'+t(k[1])+'</option>';}).join('')+'</select></label>'+
      '<label class="l"><span id="aNameLbl">'+t('اسم الطبيب')+'</span><input name="doctor" required></label><label class="l" id="aSpec">'+t('التخصص')+'<input name="spec"></label>'+
      '<div class="two"><label class="l">'+t('اليوم')+'<input name="date" type="date" required value="'+todayKey()+'"></label><label class="l">'+t('الوقت')+'<input name="time" type="time" required value="10:00"></label></div>'+
      '<label class="l">'+t('المكان')+'<input name="place" placeholder="'+t('اسم العيادة أو المستشفى')+'"></label>'+
      '<label class="l">'+t('تعليمات التحضير (اختياري)')+'<input name="prep" placeholder="'+t('ما قاله لك الطبيب أو المختبر، مثلاً: الصيام قبل التحليل')+'"></label>',
      function(f){var k=val(f,'kind');S.appts.push({id:uid(),kind:k,doctor:val(f,'doctor'),spec:k==='doctor'?val(f,'spec'):'',date:val(f,'date'),time:val(f,'time'),place:val(f,'place'),prep:val(f,'prep')});log({k:'appt',name:val(f,'doctor')||t(lk(AKINDS,k))});toast(t('تم حفظ الموعد'));});
  },
  delAppt:function(id){ask(t('حذف هذا الموعد؟'),function(){S.appts=S.appts.filter(function(a){return a.id!==id;});});},
  addVital:function(){
    var opts=Object.keys(TYPES).map(function(k){return '<option value="'+k+'"'+(k===vType?' selected':'')+'>'+t(TYPES[k].name)+' ('+t(TYPES[k].unit)+')</option>';}).join('');
    openForm('<h3>'+t('تسجيل قياس')+'</h3><label class="l">'+t('النوع')+'<select name="type">'+opts+'</select></label><label class="l">'+t('القيمة')+'<input name="value" required inputmode="decimal" placeholder="'+t('مثلاً 120/80 للضغط')+'"></label><label class="l">'+t('ملاحظة')+'<input name="note" placeholder="'+t('اختياري')+'"></label>',
      function(f){var v=toLatinDigits(val(f,'value')).replace(/\\/g,'/'),ts=Date.now();S.vitals.push({id:uid(),type:val(f,'type'),value:v,note:val(f,'note'),ts:ts});log({ts:ts,k:'vital',type:val(f,'type'),v:v});vType=val(f,'type');if(tab!=='today'){tab='meds';medSeg='vitals';sub=null;}toast(t('تم حفظ القياس'));});
  },
  editVital:function(id){
    var v=S.vitals.filter(function(x){return x.id===id;})[0];if(!v)return;
    var opts=Object.keys(TYPES).map(function(k){return '<option value="'+k+'"'+(k===v.type?' selected':'')+'>'+t(TYPES[k].name)+' ('+t(TYPES[k].unit)+')</option>';}).join('');
    openForm('<h3>'+t('تعديل القراءة')+'</h3><p class="s" style="margin:0">'+esc(fmtStamp(v.ts))+'</p><label class="l">'+t('النوع')+'<select name="type">'+opts+'</select></label><label class="l">'+t('القيمة')+'<input name="value" required inputmode="decimal" value="'+esc(v.value)+'"></label><label class="l">'+t('ملاحظة')+'<input name="note" value="'+esc(v.note||'')+'"></label>'+
      '<button class="btn sm link" type="button" data-act="delVital" data-id="'+id+'" style="color:var(--danger)">'+I.trash+'<span>'+t('حذف هذه القراءة')+'</span></button>',
      function(f){var old=v.ts;v.type=val(f,'type');v.value=toLatinDigits(val(f,'value')).replace(/\\/g,'/');v.note=val(f,'note');
        S.hist.forEach(function(e){if(e.k==='vital'&&e.ts===old){e.type=v.type;e.v=v.value;}});toast(t('تم حفظ التعديل'));});
  },
  delVital:function(id){ask(t('حذف هذه القراءة؟'),function(){var v=S.vitals.filter(function(x){return x.id===id;})[0];S.vitals=S.vitals.filter(function(x){return x.id!==id;});if(v)S.hist=S.hist.filter(function(e){return !(e.k==='vital'&&e.ts===v.ts);});});},
  profPhoto:function(){pickPhoto(function(u){S.profile.photo=u;log({k:'profile'});save();render();toast(t('تم حفظ الصورة'));});},
  profPhotoRm:function(){delete S.profile.photo;save();render();},
  pwSet:function(){openForm('<h3>'+t('تعيين كلمة مرور')+'</h3>'+pwFormHtml(false),savePwFromForm);},
  pwChange:function(){openForm('<h3>'+t('تغيير كلمة المرور')+'</h3>'+pwFormHtml(true),savePwFromForm);},
  pwReset:function(){
    var a=S.auth;
    openForm('<h3>'+t('إعادة تعيين كلمة المرور')+'</h3><p class="s" style="margin:0">'+t('أجب عن سؤال الأمان لتعيين كلمة مرور جديدة.')+'</p><p class="t">'+esc(t(a.q||''))+'</p>'+
      '<label class="l">'+t('إجابتك')+'<input name="ans" required autocomplete="off"></label><label class="l">'+t('كلمة المرور الجديدة')+'<input name="pw" type="password" required autocomplete="new-password"></label><label class="l">'+t('أعد كتابة كلمة المرور')+'<input name="pw2" type="password" required autocomplete="new-password"></label>',
      function(f){
        if(hashPw(normAns(val(f,'ans')),a.salt)!==a.ans){toast(t('الإجابة غير صحيحة'));return false;}
        var pw=f.elements.pw.value;if(pw.length<4){toast(t('كلمة المرور 4 أحرف أو أرقام على الأقل'));return false;}
        if(pw!==f.elements.pw2.value){toast(t('كلمتا المرور غير متطابقتين'));return false;}
        a.hash=hashPw(pw,a.salt);log({k:'pwReset'});toast(t('تم تعيين كلمة المرور الجديدة'));
      });
  },
  logout:function(){
    if(!hasPw()){
      openForm('<h3>'+t('تسجيل الخروج')+'</h3><p class="s" style="margin:0;line-height:1.7">'+t('لتسجيل الخروج يجب أن تكون لديك كلمة مرور، حتى لا يفتح أحد التطبيق بعدك. عيّن كلمة مرور الآن:')+'</p>'+pwFormHtml(false),
        function(f){if(savePwFromForm(f)===false)return false;setTimeout(lockNow,50);});
      return;
    }
    ask(t('تسجيل الخروج من التطبيق؟ ستحتاج كلمة المرور للدخول مرة أخرى.'),function(){setTimeout(lockNow,50);},t('تسجيل الخروج'));
  },
  alarmPerm:function(which){try{window.Android.openAlarmSettings(which);}catch(e){}},
  testAlarm:function(){
    if(!nativeOk('testAlarm'))return;
    var m=S.meds[0];
    var slot={id:'slot-test',time:'',label:fmtClock(Date.now()+10000),meds:[{id:'test-'+Date.now(),name:m?m.name:t('تجربة المنبّه'),dose:m?doseText(m):t('هذا تنبيه تجريبي'),photo:m&&m.photo||''}]};
    try{window.Android.testAlarm(JSON.stringify(slot));toast(t('سيرنّ المنبّه بعد 10 ثوانٍ، يمكنك قفل الهاتف'));}catch(e){}
  },
  addVitalType:function(ty){vType=ty;ACT.addVital();},
  openVitals:function(){tab='meds';medSeg='vitals';sub=null;render();window.scrollTo(0,0);},
  openProfile:function(){sub='profile';render();window.scrollTo(0,0);},
  closeSub:function(){sub=null;render();},
  editProfile:function(){startWizard(true);},
  startWizard:function(){startWizard(false);},
  moreHist:function(){histDays+=14;render();},
  botPop:function(){
    form.innerHTML='<div class="hd2" style="margin-bottom:12px"><span class="isq teal">'+I.bot+'</span><h3 style="margin:0">'+t('رسائل المساعد')+'</h3></div><div class="chat botbox">'+
      botTodayMsgs().map(function(m){return '<div class="bub bot'+(m.l?' '+m.l:'')+'">'+(m.l==='danger'?'<b>'+t('تنبيه مهم')+'</b><br>':'')+esc(m.t)+'</div>';}).join('')+
      '</div><div class="actions"><button class="btn" type="button" data-act="openBotToday">'+t('شرح أكثر')+'</button><button class="btn soft" type="button" data-close="1">'+t('إغلاق')+'</button></div>';
    onSubmit=null;openDlg();
  },
  openBotToday:function(){closeDlg();repDay=null;repDays=1;botLog=[];botAsk('summary');sub='bot';render();window.scrollTo(0,0);},
  openBot:function(){botLog=[];botAsk('summary');sub='bot';render();window.scrollTo(0,0);},
  botQ:function(q){botAsk(q);render();setTimeout(function(){window.scrollTo(0,document.body.scrollHeight);},30);},
  repSave:function(fmt){repExport(fmt,'save');},
  repShare:function(){
    form.innerHTML='<h3>'+t('مشاركة التقرير')+'</h3><p class="s" style="margin:0">'+t('اختر صيغة الملف')+'</p><div style="display:flex;flex-direction:column;gap:8px">'+
      '<button class="btn soft" type="button" data-act="repShareFmt" data-id="pdf">'+I.doc+'<span>PDF</span></button>'+
      '<button class="btn soft" type="button" data-act="repShareFmt" data-id="docx">'+I.doc+'<span>Word</span></button>'+'</div>'+
      '<div class="actions"><button class="btn soft" type="button" data-close="1">'+t('إلغاء')+'</button></div>';
    onSubmit=null;openDlg();
  },
  repShareFmt:function(fmt){closeDlg();repExport(fmt,'share');},
  copyReport:function(){copyText(reportText(),t('تم نسخ التقرير'));},
  backup:function(){copyText(JSON.stringify(S),t('تم نسخ النسخة الاحتياطية، احفظها في مكان آمن'));},
  restore:function(){
    openForm('<h3>'+t('استعادة نسخة احتياطية')+'</h3><label class="l">'+t('الصق النسخة الاحتياطية هنا')+'<textarea name="data" required dir="ltr" style="min-height:140px"></textarea></label>',function(f){
      try{var x=JSON.parse(val(f,'data'));if(!x||!Array.isArray(x.meds))throw 0;mem=x;localStorage.setItem(KEY,JSON.stringify(x));S=load();applyLang();toast(t('تمت الاستعادة'));}catch(e){toast(t('النسخة غير صالحة'));return false;}
    },t('استعادة'));
  },
  wipe:function(){ask(t('مسح كل البيانات؟ لا يمكن التراجع عن هذا.'),function(){var l=S.settings.lang;mem=null;try{localStorage.removeItem(KEY);}catch(e){}S=load();S.settings.lang=l;applyLang();tab='today';sub=null;setTimeout(function(){startWizard(false);},50);},t('مسح'));}
};
/* =================== report assistant (rule-based, reads only the patient's own data) =================== */
var botLog=[];
function botData(forced){
  var sel=forced||repSel(),r=buildReport(sel.days,sel.end),per={},missedL=[],skipL=[],missT={};
  r.days.forEach(function(d){d.rows.forEach(function(x){
    var n=x.m.name,o=per[n]=per[n]||{taken:0,missed:0,skipped:0,snz:0};
    o.snz+=x.n||0;
    if(x.st==='taken')o.taken++;
    else if(x.st==='missed'){o.missed++;missedL.push({n:n,k:d.k,time:x.time});missT[x.time]=(missT[x.time]||0)+1;}
    else if(x.st==='skipped'){o.skipped++;skipL.push({n:n,k:d.k});}
  });});
  var from=new Date(sel.end);from.setDate(from.getDate()-sel.days+1);from.setHours(0,0,0,0);var to=new Date(sel.end);to.setHours(23,59,59,999);
  var vit=S.vitals.filter(function(v){return v.ts>=from.getTime()&&v.ts<=to.getTime();}).sort(function(a,b){return a.ts-b.ts;});
  return {sel:sel,r:r,per:per,missedL:missedL,skipL:skipL,missT:missT,vit:vit,cond:(S.profile.cond||[])};
}
function shortDay(k){return fmtDateObj(new Date(k+'T12:00'),{weekday:'long',day:'numeric',month:'long'});}
function botDoses(D){
  var r=D.r,o=[];
  if(!S.meds.length)return [{t:t('لا توجد أدوية مسجّلة في التطبيق بعد.')}];
  if(!r.due)return [{t:t('لم يحن وقت أي جرعة في هذه المدة بعد.')}];
  var pct=Math.round(r.taken/r.due*100);
  o.push({t:t('في {0}: حان وقت {1} جرعة، وأكّدت أخذ {2} منها ({3}).',D.sel.label,r.due,r.taken,pct+'%')});
  if(pct>=90)o.push({l:'ok',t:t('التزامك بالأدوية ممتاز، أحسنت.')});
  else if(pct>=70)o.push({t:t('التزامك جيد، ويمكن أن يكون أفضل.')});
  else o.push({l:'warn',t:t('التزامك بالأدوية منخفض، وهذا قد يقلّل فائدة العلاج.')});
  if(r.snoozedTimes){
    var top=Object.keys(D.per).sort(function(a,b){return D.per[b].snz-D.per[a].snz;})[0];
    o.push({t:t('أجّلت التذكير {0} مرة.',r.snoozedTimes)+(top&&D.per[top].snz?' '+t('أكثر دواء أجّلته: {0} ({1} مرة).',top,D.per[top].snz):'')});
  }
  if(D.skipL.length)o.push({l:'warn',t:t('أوقفت تنبيه {0} جرعة: {1}.',D.skipL.length,D.skipL.slice(0,5).map(function(x){return x.n+' ('+shortDay(x.k)+')';}).join(sep()))});
  if(D.missedL.length)o.push({l:'warn',t:t('فاتتك {0} جرعة دون تسجيل: {1}.',D.missedL.length,D.missedL.slice(-5).map(function(x){return x.n+' ('+shortDay(x.k)+')';}).join(sep()))});
  if(!D.skipL.length&&!D.missedL.length)o.push({l:'ok',t:t('لم تفتك أي جرعة في هذه المدة.')});
  return o;
}
function botVitals(D){
  var o=[],by={};
  D.vit.forEach(function(v){(by[v.type]=by[v.type]||[]).push(v);});
  if(!D.vit.length)return [{t:t('لم تسجّل أي قياس في هذه المدة.')}];
  if(by.bp){var l=by.bp,hi=0,lo=0,sev=null,mid=0;
    l.forEach(function(v){var p=String(v.value).split('/'),s=+p[0],d=+p[1],st=bpStatus(v.value);if(st==='مرتفع')hi++;else if(st==='منخفض')lo++;else if(st==='أعلى من الطبيعي قليلاً')mid++;if(s>=180||d>=120)sev=v;});
    var last=l[l.length-1];
    if(sev)o.push({l:'danger',t:t('سجّلت ضغطاً مرتفعاً جداً ({0}) في {1}. هذا يحتاج انتباهاً سريعاً: إذا كان معه صداع شديد أو ألم في الصدر أو ضيق في التنفّس أو ضعف مفاجئ، اطلب مساعدة طبية فوراً.',sev.value,shortDay(dayKey(new Date(sev.ts))))});
    if(hi)o.push({l:'warn',t:t('ضغطك كان مرتفعاً في {0} من {1} قراءة (آخر قراءة {2}). راجع طبيبك.',hi,l.length,last.value)});
    if(lo)o.push({l:'warn',t:t('ضغطك كان منخفضاً في {0} من {1} قراءة. راجع طبيبك.',lo,l.length)});
    if(!hi&&!lo&&mid)o.push({t:t('ضغطك قريب من الحد الأعلى في {0} قراءة. تابع قياسه.',mid)});
    if(!hi&&!lo&&!mid)o.push({l:'ok',t:t('ضغطك كان طبيعياً في كل القراءات ({0}). آخر قراءة {1}.',l.length,last.value)});
  }
  if(by.sugar){var l2=by.sugar,h2=0,lw=0,sv=null;
    l2.forEach(function(v){var x=+v.value;if(x>180)h2++;if(x<70)lw++;if(x<54||x>300)sv=v;});
    var ls=l2[l2.length-1];
    if(sv)o.push({l:'danger',t:t('سجّلت قراءة سكر خطيرة ({0}) في {1}. إذا تكررت أو شعرت بدوخة أو تعرّق أو تشوّش، اطلب مساعدة طبية فوراً.',sv.value,shortDay(dayKey(new Date(sv.ts))))});
    if(h2)o.push({l:'warn',t:t('السكر كان مرتفعاً في {0} من {1} قراءة (آخر قراءة {2}). راجع طبيبك.',h2,l2.length,ls.value)});
    if(lw)o.push({l:'warn',t:t('السكر كان منخفضاً في {0} من {1} قراءة. انخفاض السكر يحتاج انتباهاً، راجع طبيبك.',lw,l2.length)});
    if(!h2&&!lw)o.push({l:'ok',t:t('السكر كان ضمن المعتاد في كل القراءات ({0}). آخر قراءة {1}.',l2.length,ls.value)});
  }
  if(by.temp){var l3=by.temp,mx=Math.max.apply(null,l3.map(function(v){return +String(v.value).replace(',','.')||0;})),mn=Math.min.apply(null,l3.map(function(v){return +String(v.value).replace(',','.')||99;}));
    if(mx>=39.5)o.push({l:'danger',t:t('سجّلت حرارة مرتفعة جداً ({0}). إذا استمرت، راجع طبيباً اليوم.',mx)});
    else if(mx>=38)o.push({l:'warn',t:t('سجّلت حرارة مرتفعة ({0}). إذا استمرت أكثر من يومين، راجع طبيبك.',mx)});
    else if(mn<35)o.push({l:'warn',t:t('سجّلت حرارة منخفضة ({0}). راجع طبيبك.',mn)});
    else o.push({l:'ok',t:t('حرارتك كانت طبيعية ({0} قراءة).',l3.length)});
  }
  if(by.weight){var l4=by.weight,a=parseFloat(l4[0].value),b=parseFloat(l4[l4.length-1].value);
    if(l4.length>1&&!isNaN(a)&&!isNaN(b)){var df=Math.round((b-a)*10)/10;o.push({t:df===0?t('وزنك لم يتغيّر في هذه المدة ({0} كغ).',b):(df>0?t('زاد وزنك {0} كغ في هذه المدة (من {1} إلى {2}).',df,a,b):t('نقص وزنك {0} كغ في هذه المدة (من {1} إلى {2}).',-df,a,b))});}
    else o.push({t:t('آخر وزن سجّلته: {0} كغ.',l4[l4.length-1].value)});
  }
  return o;
}
function botTips(D){
  var o=[],r=D.r,by={};D.vit.forEach(function(v){by[v.type]=1;});
  if(D.missedL.length){
    if(window.Android&&!S.settings.alarm)o.push({t:t('اختر «منبّه» في «شكل التنبيه» من الإعدادات حتى لا تفوتك الجرعات.')});
    var tm=Object.keys(D.missT).sort(function(a,b){return D.missT[b]-D.missT[a];})[0];
    if(tm&&D.missT[tm]>=2)o.push({t:t('أغلب الجرعات التي فاتتك في وقت {0}. اجعل هاتفك قريباً منك في هذا الوقت.',fmtTime(tm))});
  }
  if(r.snoozedTimes>=3)o.push({t:t('تؤجّل التذكير كثيراً. إذا كان وقت الجرعة غير مناسب لك، اسأل طبيبك أو الصيدلي إن كان يمكن تغيير موعدها.')});
  if(D.skipL.length)o.push({t:t('إذا أوقفت دواءً لسبب ما (مثل أعراض مزعجة)، أخبر طبيبك قبل أن تتركه.')});
  if(D.cond.indexOf('diabetes')>=0&&!by.sugar)o.push({t:t('في ملفك أنك مصاب بالسكري، ولم تسجّل قياس سكر في هذه المدة. سجّله بانتظام.')});
  if(D.cond.indexOf('bp')>=0&&!by.bp)o.push({t:t('في ملفك أنك مصاب بارتفاع الضغط، ولم تسجّل قياس ضغط في هذه المدة. سجّله بانتظام.')});
  var warn=botVitals(D).some(function(x){return x.l==='warn'||x.l==='danger';});
  var ap=upcomingAppts()[0];
  if(ap)o.push({t:(akind(ap)==='doctor'?t('موعدك القادم مع {0} في {1}. نزّل التقرير PDF وخذه معك.',ap.doctor,fmtDate(ap.date)):t('موعدك القادم: {0} في {1}.',apptTitle(ap),fmtDate(ap.date)))+(ap.prep?' '+t('التحضير: {0}',ap.prep):'')});
  else if(warn)o.push({t:t('عند زيارة الطبيب، نزّل التقرير PDF وخذه معك، ففيه كل قراءاتك وجرعاتك.')});
  if(!o.length)o.push({l:'ok',t:t('بياناتك في هذه المدة جيدة، استمر هكذا.')});
  return o;
}
function botSummary(D){
  var o=[{t:t('هذا شرح تقريرك: {0}.',D.sel.label)}];
  var ds=botDoses(D);o.push(ds[0]);if(ds[1])o.push(ds[1]);
  botVitals(D).forEach(function(x){if(x.l)o.push(x);});
  var tp=botTips(D);if(tp.length&&tp[0].l!=='ok')o.push({t:t('عندي {0} نصيحة لك من بياناتك. اضغط «نصائح لي».',tp.length)});
  return o;
}
function botTodayMsgs(){
  var D=botData({days:1,end:new Date(),label:t('اليوم'),single:true}),o=[],rows=D.r.days[0].rows,by={};
  D.vit.forEach(function(v){by[v.type]=1;});
  botVitals(D).forEach(function(x){if(D.vit.length&&x.l)o.push(x);});
  var due=rows.filter(function(x){return x.st==='due';}).map(function(x){return x.m.name;});
  if(due.length)o.push({l:'warn',t:t('حان وقت: {0}. لا تنسَ أن تأخذه وتؤكّد ذلك.',due.join(sep()))});
  var ms=rows.filter(function(x){return x.st==='missed';}).map(function(x){return x.m.name+' ('+fmtTime(x.time)+')';});
  if(ms.length)o.push({l:'warn',t:t('فاتتك اليوم دون تسجيل: {0}.',ms.join(sep()))});
  var sk=rows.filter(function(x){return x.st==='skipped';}).map(function(x){return x.m.name;});
  if(sk.length)o.push({t:t('أوقفت اليوم تنبيه: {0}. إذا تركته لسبب، أخبر طبيبك.',sk.join(sep()))});
  var sz=rows.filter(function(x){return x.st==='snoozed';}).map(function(x){return x.m.name;});
  if(sz.length)o.push({t:t('أجّلت: {0}. سأذكّرك مرة أخرى.',sz.join(sep()))});
  if(rows.length&&rows.every(function(x){return x.st==='taken';}))o.push({l:'ok',t:t('أحسنت، أخذت كل جرعات اليوم.')});
  if(D.cond.indexOf('diabetes')>=0&&!by.sugar)o.push({t:t('لم تسجّل قياس السكر اليوم.')});
  if(D.cond.indexOf('bp')>=0&&!by.bp)o.push({t:t('لم تسجّل قياس الضغط اليوم.')});
  var ap=upcomingAppts()[0];
  var tk=todayKey(),tm=new Date();tm.setDate(tm.getDate()+1);var tmk=dayKey(tm);
  upcomingAppts().filter(function(x){return x.date===tk||x.date===tmk;}).slice(0,2).forEach(function(ap){
    var isDoc=akind(ap)==='doctor',pr=ap.prep?' '+t('التحضير: {0}',ap.prep):'';
    if(ap.date===tk)o.push({l:ap.prep?'warn':'',t:(isDoc?t('عندك اليوم موعد مع {0} الساعة {1}. خذ التقرير PDF معك.',ap.doctor,fmtTime(ap.time)):t('عندك اليوم: {0} الساعة {1}.',apptTitle(ap),fmtTime(ap.time)))+pr});
    else o.push({l:ap.prep?'warn':'',t:(isDoc?t('غداً موعدك مع {0} الساعة {1}.',ap.doctor,fmtTime(ap.time)):t('غداً: {0} الساعة {1}.',apptTitle(ap),fmtTime(ap.time)))+pr});
  });
  var rank={danger:0,warn:1};o.sort(function(a,b){return (rank[a.l]!=null?rank[a.l]:2)-(rank[b.l]!=null?rank[b.l]:2);});
  if(!o.length)o.push({l:'ok',t:t('لا توجد تنبيهات الآن. يومك يسير بشكل جيد.')});
  return o.slice(0,4);
}
function vBotToday(){
  var h='<section class="card botbox"><div class="slot-h"><span class="hd2"><span class="isq teal">'+I.bot+'</span><span class="t">'+t('رسائل المساعد')+'</span></span><button class="btn sm link" data-act="openBotToday">'+t('شرح أكثر')+'</button></div><div class="chat">';
  botTodayMsgs().forEach(function(m){h+='<div class="bub bot'+(m.l?' '+m.l:'')+'">'+(m.l==='danger'?'<b>'+t('تنبيه مهم')+'</b><br>':'')+esc(m.t)+'</div>';});
  return h+'</div></section>';
}
var BOTQ=[['summary','ملخص التقرير'],['doses','الجرعات'],['vitals','القياسات'],['tips','نصائح لي']];
function botAsk(q){
  var D=botData(),f={summary:botSummary,doses:botDoses,vitals:botVitals,tips:botTips}[q];
  botLog.push({me:1,t:t(BOTQ.filter(function(x){return x[0]===q;})[0][1])});
  f(D).forEach(function(m){botLog.push(m);});
}
function vBot(){
  var h='<section class="card bot-note"><p class="s" style="margin:0">'+t('أنا أقرأ بياناتك المسجّلة فقط وأشرحها لك. لا أشخّص الأمراض ولا أغيّر الأدوية أو الجرعات.')+'</p></section><div class="chat">';
  botLog.forEach(function(m){
    if(m.me)h+='<div class="bub me">'+esc(m.t)+'</div>';
    else h+='<div class="bub bot'+(m.l?' '+m.l:'')+'">'+(m.l==='danger'?'<b>'+t('تنبيه مهم')+'</b><br>':'')+esc(m.t)+'</div>';
  });
  h+='</div><div class="botq">'+BOTQ.map(function(x){return '<button type="button" class="chip" data-act="botQ" data-id="'+x[0]+'">'+t(x[1])+'</button>';}).join('')+'</div>';
  return h;
}

/* =================== report files =================== */
function reportBlocks(){
  var sel=repSel(),r=buildReport(sel.days,sel.end),p=S.profile,B=[];
  function kv(a,b){if(b!==''&&b!=null)B.push({k:'kv',t:a,v:String(b)});}
  var W2={taken:t('أكّدت'),skipped:t('أوقفت التنبيه'),snoozed:t('جرعة مؤجلة'),upcoming:t('قادمة'),due:t('حان وقتها'),missed:t('فاتت')};
  B.push({k:'title',t:t('تقرير صحي')+' — Health'});
  B.push({k:'sub',t:[p.name||'',sel.label,t('أُنشئ في {0}',fmtDateObj(new Date(),{day:'numeric',month:'long',year:'numeric'}))].filter(Boolean).join(' · ')});
  B.push({k:'h',t:t('معلومات المريض')});
  kv(t('الاسم'),p.name||'');kv(t('العمر'),age(p.birth));kv(t('الجنس'),p.gender?t(p.gender):'');kv(t('فصيلة الدم'),p.blood||'');
  kv(t('الطول'),p.height?p.height+' '+t('سم'):'');kv(t('الوزن'),p.weight?p.weight+' '+t('كغ'):'');
  var cl=condList(p),al=algList(p);kv(t('أمراض مزمنة'),cl.join(sep()));kv(t('حساسية'),al.join(sep()));
  B.push({k:'h',t:t('الالتزام بالأدوية')});
  kv(t('نسبة الالتزام'),r.due?Math.round(r.taken/r.due*100)+'% ('+r.taken+'/'+r.due+')':'—');
  kv(t('أكّدت أخذها'),r.taken);kv(t('أجّلتها'),r.snoozedTimes);kv(t('أوقفت تنبيهها'),r.skipped);kv(t('فاتت دون تسجيل'),r.missed);
  if(S.meds.length){B.push({k:'h',t:t('الأدوية الحالية')});S.meds.forEach(function(m){B.push({k:'li',t:m.name+' — '+doseText(m)+' · '+fmtTime(m.time)});});}
  var vk=Object.keys(r.vitals);
  if(vk.length){B.push({k:'h',t:sel.single?t('القياسات'):t('القياسات في هذه المدة')});vk.forEach(function(ty){var v=r.vitals[ty],avg=ty==='bp'&&v.avgD!=null?Math.round(v.avg)+'/'+Math.round(v.avgD):v.avg;
    B.push({k:'li',t:t(TYPES[ty].name)+': '+t('آخر قراءة')+' '+v.last.value+' '+t(TYPES[ty].unit)+' · '+t('{0} قراءة · المتوسط {1} {2}',v.count,avg,t(TYPES[ty].unit))});});}
  B.push({k:'h',t:sel.single?t('تفاصيل اليوم'):t('التفاصيل يوماً بيوم')});
  var any=false;
  r.days.forEach(function(d){
    var vit=S.vitals.filter(function(v){return dayKey(new Date(v.ts))===d.k;});
    if(!d.rows.length&&!vit.length)return;any=true;
    if(!sel.single)B.push({k:'h3',t:fmtDate(d.k)});
    d.rows.forEach(function(x){B.push({k:'li',t:x.m.name+' ('+fmtTime(x.time)+'): '+W2[x.st]+(x.st==='taken'&&typeof x.at==='number'?' '+fmtClock(x.at):'')+(x.n?' · '+t('أُجّلت {0}',timesTxt(x.n)):'')});});
    vit.forEach(function(v){B.push({k:'li',t:t(TYPES[v.type].name)+': '+v.value+' '+t(TYPES[v.type].unit)+' · '+fmtClock(v.ts)});});
  });
  if(!any)B.push({k:'p',t:t('لا توجد جرعات أو قياسات في هذا اليوم')});
  return B;
}
function repFileName(ext){var sel=repSel(),d=repDay||todayKey();return 'Health-report-'+(sel.single?d:(repDays+'d-'+d))+'.'+ext;}
function xe(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');}
function makeDocx(B){
  var rtl=lang==='ar';
  function run(txt,o){o=o||{};return '<w:r><w:rPr><w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:cs="Arial"/>'+(o.b?'<w:b/><w:bCs/>':'')+(o.c?'<w:color w:val="'+o.c+'"/>':'')+'<w:sz w:val="'+(o.sz||22)+'"/><w:szCs w:val="'+(o.sz||22)+'"/>'+(rtl?'<w:rtl/>':'')+'</w:rPr><w:t xml:space="preserve">'+xe(txt)+'</w:t></w:r>';}
  function para(runs,o){o=o||{};return '<w:p><w:pPr>'+(o.shd?'<w:shd w:val="clear" w:color="auto" w:fill="'+o.shd+'"/>':'')+(o.bdr?'<w:pBdr><w:bottom w:val="single" w:sz="6" w:space="2" w:color="DCE4E2"/></w:pBdr>':'')+(o.pt?'<w:pBdr><w:top w:val="single" w:sz="48" w:space="4" w:color="111111"/></w:pBdr>':'')+(o.pb?'<w:pBdr><w:bottom w:val="single" w:sz="48" w:space="4" w:color="111111"/></w:pBdr>':'')+'<w:spacing w:before="'+(o.bf||0)+'" w:after="'+(o.af==null?60:o.af)+'"/>'+(o.ind?'<w:ind w:start="'+o.ind+'"/>':'')+(rtl?'<w:bidi/>':'')+'</w:pPr>'+runs+'</w:p>';}
  var body='';
  B.forEach(function(b){
    if(b.k==='title')body+=para(run(b.t,{b:1,c:'FFFFFF',sz:40}),{shd:'111111',bf:0,af:0,pt:1});
    else if(b.k==='sub')body+=para(run(b.t,{c:'FFFFFF',sz:21}),{shd:'111111',af:300,pb:1});
    else if(b.k==='h')body+=para(run(b.t,{b:1,c:'111111',sz:28}),{bdr:1,bf:280,af:100});
    else if(b.k==='h3')body+=para(run(b.t,{b:1,sz:23}),{bf:160,af:60});
    else if(b.k==='kv')body+=para(run(b.t+': ',{c:'53625F'})+run(b.v,{b:1}),{});
    else if(b.k==='li')body+=para(run('•  ',{c:'111111',b:1})+run(b.t),{ind:240});
    else body+=para(run(b.t),{});
  });
  var doc='<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>'+body+
    '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1000" w:right="1000" w:bottom="1000" w:left="1000" w:header="500" w:footer="500" w:gutter="0"/>'+(rtl?'<w:bidi/>':'')+'</w:sectPr></w:body></w:document>';
  var ct='<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>';
  var rels='<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>';
  return zipStore([['[Content_Types].xml',ct],['_rels/.rels',rels],['word/document.xml',doc]]);
}
var CRCT=null;
function crc32(u){if(!CRCT){CRCT=[];for(var n=0;n<256;n++){var c=n;for(var k=0;k<8;k++)c=c&1?0xEDB88320^(c>>>1):c>>>1;CRCT[n]=c>>>0;}}var c=0xFFFFFFFF;for(var i=0;i<u.length;i++)c=CRCT[(c^u[i])&255]^(c>>>8);return (c^0xFFFFFFFF)>>>0;}
function zipStore(files){
  var enc=new TextEncoder(),parts=[],cen=[],off=0;
  function u16(n){return [n&255,(n>>>8)&255];}function u32(n){return [n&255,(n>>>8)&255,(n>>>16)&255,(n>>>24)&255];}
  files.forEach(function(f){
    var nm=enc.encode(f[0]),data=enc.encode(f[1]),crc=crc32(data);
    var lh=[].concat(u32(0x04034b50),u16(20),u16(0x0800),u16(0),u16(0),u16(0x21),u32(crc),u32(data.length),u32(data.length),u16(nm.length),u16(0));
    parts.push(new Uint8Array(lh),nm,data);
    cen.push(new Uint8Array([].concat(u32(0x02014b50),u16(20),u16(20),u16(0x0800),u16(0),u16(0),u16(0x21),u32(crc),u32(data.length),u32(data.length),u16(nm.length),u16(0),u16(0),u16(0),u16(0),u32(0),u32(off))),nm);
    off+=lh.length+nm.length+data.length;
  });
  var cs=0;cen.forEach(function(x){cs+=x.length;});
  var end=new Uint8Array([].concat(u32(0x06054b50),u16(0),u16(0),u16(files.length),u16(files.length),u32(cs),u32(off),u16(0)));
  var all=parts.concat(cen,[end]),len=0;all.forEach(function(x){len+=x.length;});
  var out=new Uint8Array(len),p=0;all.forEach(function(x){out.set(x,p);p+=x.length;});return out;
}
function b64(u){var s='';for(var i=0;i<u.length;i+=0x8000)s+=String.fromCharCode.apply(null,u.subarray(i,i+0x8000));return btoa(s);}
function reportHtml(B){
  var rtl=lang==='ar',h='<!DOCTYPE html><html lang="'+lang+'" dir="'+(rtl?'rtl':'ltr')+'"><head><meta charset="utf-8"><title>'+xe(repFileName('pdf'))+'</title><style>@page{size:A4;margin:16mm}body{font-family:system-ui,Arial,sans-serif;color:#10201E;font-size:11pt;margin:0}'+
    '.hd{background:#111111;color:#fff;padding:18px 20px;border-radius:10px;margin-bottom:10px;-webkit-print-color-adjust:exact;print-color-adjust:exact}.hd h1{margin:0 0 6px;font-size:20pt}.hd p{margin:0;color:#D2D2D2}'+
    'h2{color:#111111;font-size:13pt;border-bottom:1px solid #DCE4E2;padding-bottom:4px;margin:18px 0 6px}h3{font-size:11.5pt;margin:12px 0 4px}.kv{display:flex;justify-content:space-between;border-bottom:1px solid #EEF1F0;padding:4px 0}.kv span{color:#53625F}ul{margin:0;padding-inline-start:18px}li{margin:3px 0}li::marker{color:#111111}</style></head><body>';
  var t1='',t2='',inUl=false;B.forEach(function(b){if(b.k==='title')t1=b.t;if(b.k==='sub')t2=b.t;});
  h+='<div class="hd"><h1>'+xe(t1)+'</h1><p>'+xe(t2)+'</p></div>';
  B.forEach(function(b){
    if(b.k==='title'||b.k==='sub')return;
    if(b.k!=='li'&&inUl){h+='</ul>';inUl=false;}
    if(b.k==='h')h+='<h2>'+xe(b.t)+'</h2>';else if(b.k==='h3')h+='<h3>'+xe(b.t)+'</h3>';
    else if(b.k==='kv')h+='<div class="kv"><span>'+xe(b.t)+'</span><b>'+xe(b.v)+'</b></div>';
    else if(b.k==='li'){if(!inUl){h+='<ul>';inUl=true;}h+='<li>'+xe(b.t)+'</li>';}
    else h+='<p>'+xe(b.t)+'</p>';
  });
  return h+(inUl?'</ul>':'')+'</body></html>';
}
window.onReportFile=function(what,ok){
  if(what==='saved')toast(ok?t('تم حفظ التقرير في التنزيلات'):t('تعذّر حفظ الملف'));
  else if(!ok)toast(what==='share'?t('تعذّرت المشاركة'):t('تعذّر فتح الملف'));
};
function repExport(fmt,action){
  var B=reportBlocks(),name=repFileName(fmt);
  if(nativeOk('reportFile')){
    var made='';
    try{
      if(fmt==='pdf')made=window.Android.makePdf(JSON.stringify({rtl:lang==='ar',name:name,footer:'Health · '+repSel().label,blocks:B}));
      else if(fmt==='docx')made=window.Android.writeFile(name,b64(makeDocx(B)));
      else made=window.Android.writeFile(name,b64(new TextEncoder().encode(reportText())));
    }catch(e){made='';}
    if(!made){toast(t('تعذّر حفظ الملف'));return;}
    window.Android.reportFile(made,action);return;
  }
  // browser / laptop
  if(fmt==='pdf'){
    var fr=document.createElement('iframe');fr.style.cssText='position:fixed;width:0;height:0;border:0;opacity:0';document.body.appendChild(fr);
    fr.contentDocument.open();fr.contentDocument.write(reportHtml(B));fr.contentDocument.close();
    toast(t('اختر «حفظ بتنسيق PDF» من نافذة الطباعة'));
    setTimeout(function(){try{fr.contentWindow.focus();fr.contentWindow.print();}catch(e){}setTimeout(function(){fr.remove();},60000);},400);
    return;
  }
  var blob=fmt==='docx'?new Blob([makeDocx(B)],{type:'application/vnd.openxmlformats-officedocument.wordprocessingml.document'}):new Blob([reportText()],{type:'text/plain'});
  if(action==='share'){
    try{var file=new File([blob],name,{type:blob.type});
      if(navigator.canShare&&navigator.canShare({files:[file]})){navigator.share({files:[file],title:name}).catch(function(){});return;}}catch(e){}
    if(fmt==='txt'&&navigator.share){navigator.share({title:name,text:reportText()}).catch(function(){});return;}
  }
  var a=document.createElement('a');a.href=URL.createObjectURL(blob);a.download=name;document.body.appendChild(a);a.click();
  setTimeout(function(){URL.revokeObjectURL(a.href);a.remove();},2000);
  toast(action==='share'?t('المشاركة غير متاحة هنا، فحُفظ الملف'):t('تم تنزيل التقرير'));
}
function copyText(s,ok){
  if(nativeOk('copy')){try{window.Android.copy(s);toast(ok);return;}catch(e){}}
  try{navigator.clipboard.writeText(s).then(function(){toast(ok);},function(){toast(t('تعذّر النسخ'));});}catch(e){toast(t('تعذّر النسخ'));}
}

document.addEventListener('click',function(e){
  if(e.target.closest('[data-w]'))return;
  var b=e.target.closest('[data-act],[data-go],[data-tab],[data-vtype],[data-seg],[data-rep],[data-rday],[data-hf],[data-lang],[data-theme-set],[data-fs],[data-snz],[data-alarm]');
  if(!b)return;
  if(b.dataset.tab)return go(b.dataset.tab);
  if(b.dataset.go)return go(b.dataset.go);
  if(b.dataset.vtype){vType=b.dataset.vtype;return render();}
  if(b.dataset.seg){medSeg=b.dataset.seg;return render();}
  if(b.dataset.rep){repDays=+b.dataset.rep;repDay=null;return render();}
  if(b.dataset.rday){var tk=todayKey();if(b.dataset.rday===tk){repDay=null;repDays=1;}else repDay=(repDay===b.dataset.rday?null:b.dataset.rday);return render();}
  if(b.dataset.hf){histFilter=b.dataset.hf;return render();}
  if(b.dataset.lang){S.settings.lang=b.dataset.lang;applyLang();save();return render();}
  if(b.dataset.fs){S.settings.fs=+b.dataset.fs;applyLang();save();return render();}
  if(b.dataset.themeSet){S.settings.theme=b.dataset.themeSet;applyLang();save();return render();}
  if(b.dataset.snz){S.settings.snooze=+b.dataset.snz;save();return render();}
  if(b.dataset.alarm){S.settings.alarm=b.dataset.alarm==='1';save();return render();}
  var f=ACT[b.dataset.act];if(f){e.preventDefault();f(b.dataset.id,b);}
});

/* =================== in-app reminders =================== */
var fired={};
function checkReminders(){
  var hm=nowHM(),now=Date.now(),due=[];
  dayStatus(todayKey()).forEach(function(x){
    var key=null,z=mapOn('snz',todayKey())[x.m.id];
    if(x.st==='due'&&x.time===hm)key=todayKey()+x.m.id+x.time;
    if(z&&z.until&&z.until<=now&&z.until>now-60000)key=todayKey()+x.m.id+'s'+z.until;
    if(key&&!fired[key]){fired[key]=1;due.push(x.m.name);}
  });
  if(due.length){render();if(!window.Android){toast(t('حان وقت {0}',due.join(sep())));try{if(navigator.vibrate)navigator.vibrate([200,100,200]);}catch(e){}}}
}
/* =================== Lara (AI assistant) =================== */
var laraBusy=false,laraPending=null;
function laraNative(){return nativeOk('laraData');}
function laraLoad(){try{return JSON.parse(window.Android.laraData()||'{}');}catch(e){return {};}}
function laraStore(L){try{window.Android.laraSave(JSON.stringify(L));}catch(e){}}
function laraDay(L,k){L.days=L.days||{};return L.days[k]=L.days[k]||{};}
function laraTasks(L,k){return (L.tasks||[]).filter(function(x){var alive=x.active!==false||(x.until&&k<x.until);if(!alive)return false;return x.daily?(x.since||'')<=k:x.day===k;});}
function laraSettings(L){var s=L.settings||{};return {on:s.on!==false,morning:s.morning||'08:00',check:s.check||'14:00',evening:s.evening||'21:00'};}
function laraSyncState(){
  try{if(!nativeOk('laraSync'))return;window.Android.laraSync(JSON.stringify(S,function(k,v){return (k==='photo'||k==='hist')?undefined:v;}));}catch(e){}
}
function vLara(){
  if(!laraNative())return '<section class="card"><p class="t">'+t('لارا تشتغل في تطبيق الأندرويد')+'</p><p class="s">'+t('حمّل التطبيق على جوالك عشان تكلّمها وترسل لك التنبيهات.')+'</p></section>';
  var L=laraLoad(),k=todayKey(),h='';
  if(!window.Android.laraHasKey()){
    return '<section class="card lr-setup"><p class="t">'+t('هلا! أنا لارا 🌿')+'</p><p class="s" style="margin-bottom:12px">'+t('أتابع أدويتك وقياساتك وعاداتك ومهامك، وأرسل لك ملخص الصبح والمساء وأذكّرك باللي فاتك.')+'</p>'+
      '<form id="laraKeyF"><label class="l">'+t('مفتاح Claude API')+'<input id="laraKey" type="password" dir="ltr" autocomplete="off" placeholder="sk-ant-..." required></label>'+
      '<button class="btn" type="submit" style="width:100%;margin-top:10px">'+t('ابدأ مع لارا')+'</button></form>'+
      '<p class="s" style="margin-top:10px">'+t('تاخذ المفتاح من console.anthropic.com. يبقى على جوالك فقط، وكل رسالة تُحسب من رصيدك هناك.')+'</p></section>';
  }
  var d=laraDay(L,k),water=+d.water_cups||0;
  h+='<section class="card"><p class="t" style="margin-bottom:10px">'+t('يومك')+'</p>';
  h+='<div class="lr-r"><span class="lr-l">'+t('الماء')+'</span><span class="lr-cups">';
  for(var i=0;i<8;i++)h+='<button type="button" class="lr-cup'+(i<water?' on':'')+'" data-lh="water_cups" data-lv="'+(water===i+1?i:i+1)+'" aria-label="'+t('{0} أكواب',i+1)+'"></button>';
  h+='</span><b class="lr-v">'+water+'/8</b></div>';
  [['sleep_hours','النوم',0.5,'س'],['steps','المشي',1000,''],['exercise_min','الرياضة',10,'د']].forEach(function(m){
    var v=+d[m[0]]||0;
    h+='<div class="lr-r"><span class="lr-l">'+t(m[1])+'</span><span class="grow"></span><button type="button" class="chip lr-b" data-lh="'+m[0]+'" data-lv="'+Math.max(0,v-m[2])+'">−</button><b class="lr-v">'+(m[0]==='steps'?v.toLocaleString():v)+(m[3]?' '+t(m[3]):'')+'</b><button type="button" class="chip lr-b" data-lh="'+m[0]+'" data-lv="'+(v+m[2])+'">+</button></div>';
  });
  [['mood','المزاج',['😞','😕','😐','🙂','😄']],['energy','الطاقة',['1','2','3','4','5']]].forEach(function(m){
    h+='<div class="lr-r"><span class="lr-l">'+t(m[1])+'</span><span class="chips">'+m[2].map(function(f,i){return '<button type="button" class="chip lr-b" data-lh="'+m[0]+'" data-lv="'+(i+1)+'" aria-pressed="'+(+d[m[0]]===i+1)+'">'+f+'</button>';}).join('')+'</span></div>';
  });
  h+='</section>';
  var ts=laraTasks(L,k),done=d.done||[];
  h+='<section class="card"><p class="t" style="margin-bottom:6px">'+t('مهام اليوم')+'</p><div class="list">';
  h+=ts.length?ts.map(function(x){var on=done.indexOf(x.id)>=0;return '<div class="row lr-task'+(on?' on':'')+'"><button type="button" class="lr-chk'+(on?' on':'')+'" data-lt="'+esc(x.id)+'" aria-label="'+t('تم')+'"></button><span class="grow">'+esc(x.title)+'</span>'+(x.daily?'<span class="s">'+t('يومي')+'</span>':'')+'<button type="button" class="chip lr-b" data-ldel="'+esc(x.id)+'" aria-label="'+t('حذف')+'">×</button></div>';}).join(''):'<p class="s">'+t('ما فيه مهام. أضف وحدة أو قل للارا.')+'</p>';
  h+='</div><form id="laraTaskF" class="lr-add"><input id="laraTaskT" placeholder="'+t('مهمة جديدة')+'"><select id="laraTaskD"><option value="1">'+t('كل يوم')+'</option><option value="0">'+t('اليوم بس')+'</option></select><button class="btn" type="submit">'+t('أضف')+'</button></form>';
  var yk=dayKey(new Date(Date.now()-864e5)),yd=laraDay(L,yk),yt=laraTasks(L,yk),ym=yt.filter(function(x){return (yd.done||[]).indexOf(x.id)<0;});
  if(yt.length)h+='<p class="s" style="margin-top:10px">'+(ym.length?t('أمس نقص: {0}',ym.map(function(x){return x.title;}).join('، ')):t('أمس كمّلت كل مهامك 👏'))+'</p>';
  h+='</section>';
  var chat=(L.chat||[]).slice(-20);
  h+='<section class="card"><p class="t">'+t('كلّم لارا')+'</p><div class="chat" id="laraChat">';
  if(!chat.length&&!laraPending)h+='<div class="bub bot">'+t('هلا! قل لي وش سويت اليوم، مثلاً: «شربت ٣ أكواب وأخذت دواء الصبح»، أو اطلب مني أضيف مهمة أو أحلل أسبوعك.')+'</div>';
  chat.forEach(function(m){h+='<div class="bub '+(m.r==='u'?'me':'bot')+'">'+esc(m.t)+'</div>';});
  if(laraPending)h+='<div class="bub me">'+esc(laraPending)+'</div>';
  if(laraBusy)h+='<div class="bub bot lr-typing">'+t('لارا تكتب…')+'</div>';
  h+='</div><form id="laraAskF" class="lr-add"><input id="laraAskT" placeholder="'+t('اكتب للارا…')+'" autocomplete="off"><button class="btn" type="submit"'+(laraBusy?' disabled':'')+'>'+t('أرسل')+'</button></form>';
  h+='<div class="chips" style="margin-top:10px">'+[['morning','ملخص الصبح'],['evening','مراجعة المساء'],['q:حللي آخر ٧ أيام: أدويتي وقياساتي ونومي ومائي ومشيي، وش الملاحظات والنصائح؟','تحليل الأسبوع'],['check','وش فاتني اليوم؟']].map(function(q){return '<button type="button" class="chip" data-lq="'+esc(q[0])+'">'+t(q[1])+'</button>';}).join('')+'</div></section>';
  var st=laraSettings(L),mem=L.memory||[];
  h+='<section class="card"><details><summary class="t">'+t('إعدادات لارا')+'</summary><form id="laraSetF" style="margin-top:12px">'+
    '<label class="row" style="margin-bottom:10px"><input type="checkbox" id="laraOn" style="width:auto;min-height:0"'+(st.on?' checked':'')+'><span>'+t('ترسل لي إشعارات لحالها')+'</span></label>'+
    '<div class="lr-times"><label class="l">'+t('الصبح')+'<input type="time" id="laraM" value="'+esc(st.morning)+'"></label><label class="l">'+t('الظهر')+'<input type="time" id="laraC" value="'+esc(st.check)+'"></label><label class="l">'+t('المساء')+'<input type="time" id="laraE" value="'+esc(st.evening)+'"></label></div>'+
    '<button class="btn" type="submit" style="width:100%;margin-top:10px">'+t('حفظ')+'</button></form>';
  if(mem.length)h+='<p class="t" style="margin-top:14px">'+t('أشياء تتذكرها لارا')+'</p><div class="list">'+mem.map(function(m,i){return '<div class="row"><span class="grow s">'+esc(m)+'</span><button type="button" class="chip lr-b" data-lmem="'+i+'" aria-label="'+t('حذف')+'">×</button></div>';}).join('')+'</div>';
  h+='<div class="chips" style="margin-top:14px"><button type="button" class="chip" data-lkey="1">'+t('تغيير المفتاح')+'</button><button type="button" class="chip" data-lclear="1">'+t('مسح المحادثة')+'</button></div></details></section>';
  return h;
}
function laraScroll(){var c=document.getElementById('laraChat');if(c)setTimeout(function(){c.lastElementChild&&c.lastElementChild.scrollIntoView({block:'end'});},30);}
function laraSend(text,kind){
  if(laraBusy||!laraNative())return;
  laraBusy=true;
  if(kind){window.Android.laraBrief(kind);}
  else{laraPending=text;window.Android.laraAsk(text);}
  render();laraScroll();
}
window.onLaraReply=function(){
  /* Lara already saved the exchange to her chat; just refresh. */
  laraBusy=false;laraPending=null;
  laraApplyEvents();
  if(tab==='lara'&&!sub){render();laraScroll();}
};
window.openLara=function(){tab='lara';sub=null;render();laraScroll();};
function laraApplyEvents(){
  try{
    if(!nativeOk('laraPull'))return;
    var ev=JSON.parse(window.Android.laraPull()||'[]'),n=0;
    ev.forEach(function(e){if(e.k==='vital'&&TYPES[e.type]){var ts=e.ts||Date.now();S.vitals.push({id:uid(),type:e.type,value:String(e.value),note:t('لارا'),ts:ts});log({ts:ts,k:'vital',type:e.type,v:String(e.value)});n++;}});
    if(n)save();
  }catch(e){}
}
document.addEventListener('click',function(e){
  var b=e.target.closest('[data-lh],[data-lt],[data-ldel],[data-lq],[data-lmem],[data-lkey],[data-lclear]');
  if(!b||!laraNative())return;
  var L=laraLoad(),k=todayKey(),d=laraDay(L,k);
  if(b.dataset.lh){d[b.dataset.lh]=+b.dataset.lv;}
  else if(b.dataset.lt){var id=b.dataset.lt,dn=d.done||[];d.done=dn.indexOf(id)>=0?dn.filter(function(x){return x!==id;}):dn.concat([id]);}
  else if(b.dataset.ldel){(L.tasks||[]).forEach(function(x){if(x.id===b.dataset.ldel){x.active=false;x.until=k;}});}
  else if(b.dataset.lmem){L.memory=(L.memory||[]).filter(function(_,i){return i!==+b.dataset.lmem;});}
  else if(b.dataset.lclear){L.chat=[];}
  else if(b.dataset.lkey){window.Android.laraSetKey('');return render();}
  else if(b.dataset.lq){var q=b.dataset.lq;if(q.indexOf('q:')===0)laraSend(q.slice(2));else laraSend('',q);return;}
  laraStore(L);render();
});
document.addEventListener('submit',function(e){
  var f=e.target;if(!f||!/^lara/.test(f.id||''))return;
  e.preventDefault();
  if(f.id==='laraKeyF'){var key=document.getElementById('laraKey').value.trim();if(key.indexOf('sk-ant-')!==0){toast(t('المفتاح لازم يبدأ بـ sk-ant-'));return;}window.Android.laraSetKey(key);toast(t('تم! لارا جاهزة'));return render();}
  if(f.id==='laraAskF'){var q=document.getElementById('laraAskT').value.trim();if(q)laraSend(q);return;}
  var L=laraLoad();
  if(f.id==='laraTaskF'){var tt=document.getElementById('laraTaskT').value.trim();if(!tt)return;var daily=document.getElementById('laraTaskD').value==='1';L.tasks=L.tasks||[];var x={id:Date.now().toString(36),title:tt,daily:daily,since:todayKey(),active:true};if(!daily)x.day=todayKey();L.tasks.push(x);}
  if(f.id==='laraSetF'){L.settings={on:document.getElementById('laraOn').checked,morning:document.getElementById('laraM').value||'08:00',check:document.getElementById('laraC').value||'14:00',evening:document.getElementById('laraE').value||'21:00'};toast(t('تم الحفظ'));}
  laraStore(L);render();
},true);

setInterval(checkReminders,20000);

applyLang();
render();
if(hasPw()){locked=true;renderLock();}
checkReminders();
if(!S.profile.name&&!S.profile.done)startWizard(false);
save();
if(window.onNativeEvents)window.onNativeEvents();
try{if(nativeOk('laraOpened')&&window.Android.laraOpened())window.openLara();}catch(e){}
connectDb();
})();
