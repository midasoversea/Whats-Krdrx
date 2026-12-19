const H = { "content-type": "application/json; charset=utf-8" };
const API = "https://api.github.com";
async function tg(env, method, payload) {
  const r = await fetch("https://api.telegram.org/bot" + env.TELEGRAM_BOT_TOKEN + "/" + method, { method:"POST", headers:H, body:JSON.stringify(payload) });
  const j = await r.json(); if (!r.ok || !j.ok) throw new Error(j.description || "Telegram API error"); return j.result;
}
async function send(env, chat, text) { return tg(env,"sendMessage",{chat_id:chat,text:String(text).slice(0,3900),disable_web_page_preview:true}); }
async function gh(env, path, method="GET", body) {
  const r = await fetch(API + path,{method,headers:{authorization:"Bearer "+env.GITHUB_DISPATCH_TOKEN,accept:"application/vnd.github+json","content-type":"application/json","x-github-api-version":"2022-11-28","user-agent":"telegram-android-developer"},body:body?JSON.stringify(body):undefined});
  if (!r.ok) throw new Error("GitHub API "+r.status+": "+(await r.text()).slice(0,300));
  return r.status===204?null:r.json();
}
const key = id => "projects:"+id, activeKey = id => "active:"+id;
async function projects(env,id){ return await env.PROJECTS.get(key(id),"json") || []; }
function slug(s){return String(s||"").toLowerCase().normalize("NFKD").replace(/[^a-z0-9]+/g,"-").replace(/^-|-$/g,"").slice(0,80);}
function b64(s){const bytes=new TextEncoder().encode(s);let bin="";for(const b of bytes)bin+=String.fromCharCode(b);return btoa(bin);}
async function putFile(env,repo,path,content,branch){
  await gh("/repos/"+repo+"/contents/"+path,"PUT",{message:"Bootstrap Android project: "+path,content:b64(content),branch});
}
async function createProject(env,id,chat,raw){
  const parts=raw.split("|").map(x=>x.trim()), name=slug(parts[0]), desc=parts.slice(1).join(" | ") || "Android Kotlin and Jetpack Compose project";
  if(!name) throw new Error("Format: /new nama-proyek | deskripsi");
  const repo=env.GITHUB_OWNER+"/"+name;
  const created=await gh("/user/repos","POST",{name,description:desc,private:true,auto_init:true,has_issues:true,has_wiki:false});
  const branch=created.default_branch || "main";
  const files={
    "settings.gradle.kts":'pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }\ndependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }\nrootProject.name = "'+name+'"\ninclude(":app")\n',
    "build.gradle.kts":'plugins { id("com.android.application") version "8.13.0" apply false; id("org.jetbrains.kotlin.android") version "2.2.20" apply false; id("org.jetbrains.kotlin.plugin.compose") version "2.2.20" apply false }\n',
    "gradle.properties":"org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8\nandroid.useAndroidX=true\nkotlin.code.style=official\n",
    "app/build.gradle.kts":'plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }\nandroid { namespace = "com.krdrx.app'+name.replace(/-/g,"")+'"; compileSdk = 36; defaultConfig { applicationId = "com.krdrx.app'+name.replace(/-/g,"")+'"; minSdk = 23; targetSdk = 35; versionCode = 1; versionName = "1.0" } }\ndependencies { implementation("androidx.core:core-ktx:1.17.0"); implementation("androidx.activity:activity-compose:1.11.0"); implementation(platform("androidx.compose:compose-bom:2025.10.00")); implementation("androidx.compose.ui:ui"); implementation("androidx.compose.ui:ui-tooling-preview"); implementation("androidx.compose.material3:material3"); debugImplementation("androidx.compose.ui:ui-tooling") }\n',
    "app/src/main/AndroidManifest.xml":'<?xml version="1.0" encoding="utf-8"?>\n<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:theme="@android:style/Theme.Material.Light.NoActionBar" android:label="'+name+'"><activity android:name=".MainActivity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>\n',
    ["app/src/main/java/com/krdrx/app"+name.replace(/-/g,"")+"/MainActivity.kt"]:'package com.krdrx.app'+name.replace(/-/g,"")+'\n\nimport android.os.Bundle\nimport androidx.activity.ComponentActivity\nimport androidx.activity.compose.setContent\nimport androidx.compose.material3.MaterialTheme\nimport androidx.compose.material3.Surface\nimport androidx.compose.material3.Text\nimport androidx.compose.foundation.layout.*\nimport androidx.compose.ui.Alignment\nimport androidx.compose.ui.Modifier\n\nclass MainActivity : ComponentActivity() { override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("'+name+'") } } } } } }\n',
    "README.md":"# "+name+"\n\n"+desc+"\n\nAndroid project using Kotlin and Jetpack Compose. Managed through Telegram AI Developer.\n",
  };
  for(const [path,content] of Object.entries(files)) await putFile(env,repo,path,content,branch);
  const list=await projects(env,id); list.push({name,repo,description:desc,branch,url:created.html_url});
  await env.PROJECTS.put(key(id),JSON.stringify(list)); await env.PROJECTS.put(activeKey(id),JSON.stringify(list[list.length-1]));
  await send(env,chat,"Repository privat berhasil dibuat dan kerangka Android ditambahkan.\n"+created.html_url+"\nProyek aktif: "+repo+"\nGunakan /build untuk menguji build.");
}
export default {
 async fetch(request,env){
  if(request.method==="GET"){const url=new URL(request.url);if(url.pathname==="/register"){const result=await tg(env,"setWebhook",{url:url.origin,secret_token:env.TELEGRAM_WEBHOOK_SECRET,allowed_updates:["message"]});return Response.json({ok:true,webhook_registered:result})}return Response.json({ok:true,service:"Telegram Android AI Developer",register:url.origin+"/register"})}
  if(request.method!=="POST") return Response.json({ok:false},{status:405});
  if(request.headers.get("X-Telegram-Bot-Api-Secret-Token")!==env.TELEGRAM_WEBHOOK_SECRET) return Response.json({ok:false},{status:401});
  let u;try{u=await request.json()}catch{return Response.json({ok:false},{status:400})}
  const m=u.message;if(!m||!m.from||!m.chat||m.chat.type!=="private"||String(m.from.id)!==String(env.AUTHORIZED_TELEGRAM_USER_ID))return Response.json({ok:true,ignored:true});
  const chat=m.chat.id,id=String(m.from.id),match=String(m.text||"").trim().match(/^\/([a-z_]+)(?:@\w+)?(?:\s+([\s\S]*))?$/);
  if(!match){await send(env,chat,"Gunakan /help.");return Response.json({ok:true})}
  const cmd=match[1].toLowerCase(),arg=(match[2]||"").trim();
  try{
   if(["start","help"].includes(cmd)){await send(env,chat,"Telegram Android AI Developer\n/projects\n/add nama-repository | branch\n/new nama-proyek | deskripsi\n/use nama-repository\n/ask pertanyaan\n/analyze instruksi\n/fix perubahan\n/test\n/build\n/status");return Response.json({ok:true})}
   if(cmd==="projects"){const p=await projects(env,id);const active=await env.PROJECTS.get(activeKey(id),"json");await send(env,chat,p.length?p.map(x=>(x.repo===active?.repo?"[AKTIF] ":"")+x.repo).join("\n"):"Belum ada proyek. Gunakan /new nama-proyek.");return Response.json({ok:true})}
   if(cmd==="new"){await createProject(env,id,chat,arg);return Response.json({ok:true})}
   if(cmd==="add"){const a=arg.split("|").map(x=>x.trim()),repo=a[0].includes("/")?a[0]:env.GITHUB_OWNER+"/"+a[0],branch=a[1]||"main";if(!repo.startsWith(env.GITHUB_OWNER+"/"))throw new Error("Repository harus berada di akun "+env.GITHUB_OWNER);const meta=await gh("/repos/"+repo);const list=await projects(env,id);let item=list.find(x=>x.repo===repo);if(!item){item={name:meta.name,repo,description:"Existing Android project",branch,url:meta.html_url};list.push(item)}else item.branch=branch;await env.PROJECTS.put(key(id),JSON.stringify(list));await env.PROJECTS.put(activeKey(id),JSON.stringify(item));await send(env,chat,"Repository ditambahkan dan dipilih: "+repo+" ("+branch+")");return Response.json({ok:true})}
   if(cmd==="use"){const p=await projects(env,id);const found=p.find(x=>x.repo.toLowerCase()===arg.toLowerCase()||x.name.toLowerCase()===slug(arg));if(!found)throw new Error("Proyek tidak ditemukan. Gunakan /projects.");await env.PROJECTS.put(activeKey(id),JSON.stringify(found));await send(env,chat,"Proyek aktif: "+found.repo+" ("+found.branch+")");return Response.json({ok:true})}
   const selected=await env.PROJECTS.get(activeKey(id),"json");const repo=selected?.repo;if(!repo)throw new Error("Pilih proyek dengan /use atau buat proyek dengan /new.");
   if(cmd==="status"){const data=await gh("/repos/"+env.GITHUB_OWNER+"/"+env.GITHUB_REPO+"/actions/runs?per_page=1");const run=data.workflow_runs?.[0];await send(env,chat,run?run.name+"\n"+run.status+" / "+(run.conclusion||"running")+"\n"+run.html_url:"Belum ada workflow.");return Response.json({ok:true})}
   if(!["ask","analyze","fix","test","build"].includes(cmd))throw new Error("Perintah tidak dikenal. Gunakan /help.");
   if(["ask","analyze","fix"].includes(cmd)&&!arg)throw new Error("Tambahkan instruksi setelah perintah.");
   await gh("/repos/"+env.GITHUB_OWNER+"/"+env.GITHUB_REPO+"/dispatches","POST",{event_type:"telegram_command",client_payload:{command:cmd,prompt:arg,chat_id:String(chat),telegram_user_id:id,target_repo:repo,base_ref:selected.branch||"main"}});
   await send(env,chat,"Diteruskan ke GitHub Actions: "+cmd+"\nProyek: "+repo);
  }catch(e){await send(env,chat,"Gagal: "+e.message)}
  return Response.json({ok:true});
 }
};
