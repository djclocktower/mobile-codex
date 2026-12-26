'use strict';
// Normalization follows CodePet's chat-events.js (MIT; see CODEPET-LICENSE),
// extended for session ids, streamed AGY steps, and failures with partial text.
// A 'step' is something the agent did with one of its own tools. The app's tools
// ("mobile") are left out: the app runs them itself and knows more about them.
const ownServers=['mobile','attachments'];
const words=name=>{const text=String(name||'').replace(/([a-z])([A-Z])/g,'$1 $2').replace(/[_\-.]+/g,' ').trim().toLowerCase();return text?text[0].toUpperCase()+text.slice(1):'Use a tool';};
const first=(input,...names)=>{for(const name of names)if(typeof input?.[name]==='string'&&input[name])return input[name];return '';};
const block=(sign,text)=>text?text.replace(/\n$/,'').split('\n').map(line=>sign+line+'\n').join(''):'';
const count=text=>text?text.replace(/\n$/,'').split('\n').length:0;
const hunk=(path,before,after)=>(before||after)&&`--- a/${path}\n+++ b/${path}\n@@ -1,${count(before)} +1,${count(after)} @@\n${block('-',before)}${block('+',after)}`;
const created=(path,text)=>text&&`--- /dev/null\n+++ b/${path}\n@@ -0,0 +1,${count(text)} @@\n${block('+',text)}`;
function step(name,input={}) {
  // Gemini calls a connected tool by its full name, or through one tool that takes the name.
  const mcp=name==='call_mcp_tool'?[name,first(input,'ServerName'),first(input,'ToolName')]:/^mcp__(.+?)__(.+)$/.exec(name)||/^mcp_(mobile|attachments)_(.+)$/.exec(name);
  if(mcp?.[2])return ownServers.includes(mcp[1])?null:{kind:'tool',title:words(mcp[2])+' ('+mcp[1]+')'};
  if(/^mobile_|^read_attached_images$/.test(name))return null;
  const path=first(input,'file_path','notebook_path','path','AbsolutePath','TargetFile','Path','NotebookPath');
  switch(String(name).toLowerCase()) {
    case 'bash': case 'run_command': return {kind:'command',title:first(input,'command','CommandLine')};
    case 'read': case 'read_file': case 'view_file': return {kind:'read',title:path,path};
    case 'edit': case 'edit_file': case 'replace_file_content': case 'multi_replace_file_content': return {kind:'edit',title:path,path,diff:hunk(path,first(input,'old_string'),first(input,'new_string'))};
    case 'multiedit': return {kind:'edit',title:path,path,diff:(input.edits||[]).map((e,i)=>hunk(path,e.old_string,e.new_string).split('\n').slice(i?2:0).join('\n')).join('')};
    case 'notebookedit': case 'notebook_edit': return {kind:'edit',title:path,path};
    case 'write': case 'write_file': case 'write_to_file': return {kind:'edit',title:path,path,diff:created(path,first(input,'content'))};
    case 'grep': case 'glob': case 'grep_search': case 'code_search': case 'find_by_name': return {kind:'search',title:first(input,'pattern','Query','Pattern')};
    case 'ls': case 'list_dir': return {kind:'list',title:path||first(input,'DirectoryPath'),path};
    case 'webfetch': case 'read_url_content': return {kind:'web',title:first(input,'url','Url','prompt')};
    case 'websearch': case 'web_search': case 'search_web': return {kind:'web',title:first(input,'query')||'Search the web'};
    case 'todowrite': case 'toolsearch': return null;
    default: return {kind:'tool',title:first(input,'description')||words(name)};
  }
}
const plain=content=>typeof content==='string'?content:Array.isArray(content)?content.map(part=>part?.text||'').filter(Boolean).join('\n'):'';
/** Claude reports the exact change of a file next to the tool's result. */
function patch(result) {
  if(!result||typeof result!=='object'||typeof result.filePath!=='string')return {};
  if(result.type==='create')return {kind:'create',diff:created(result.filePath,String(result.content||''))};
  if(!Array.isArray(result.structuredPatch)||!result.structuredPatch.length)return {};
  return {diff:`--- a/${result.filePath}\n+++ b/${result.filePath}\n`+result.structuredPatch.map(h=>`@@ -${h.oldStart},${h.oldLines} +${h.newStart},${h.newLines} @@\n${h.lines.join('\n')}\n`).join('')};
}
function normalize(provider, e) {
  const out=[];
  const id=e.session_id||e.conversation_id||e.result?.conversation_id;
  if(id)out.push({kind:'session',id});
  if(provider==='claude') {
    const inner=e.event;
    if(e.type==='stream_event'&&inner?.type==='content_block_delta'&&inner.delta?.type==='text_delta')out.push({kind:'delta',text:inner.delta.text||''});
    if(e.type==='stream_event'&&inner?.type==='content_block_delta'&&inner.delta?.type==='thinking_delta')out.push({kind:'thinking',text:inner.delta.thinking||''});
    if(e.type==='stream_event'&&inner?.content_block?.type==='tool_use')out.push({kind:'status',status:'working'});
    if(e.type==='assistant')for(const part of e.message?.content||[]) {
      const found=/^(?:server_)?tool_use$/.test(part.type)&&step(part.name,part.input);
      if(found)out.push({kind:'step',step:{id:part.id,...found,state:'running'}});
    }
    if(e.type==='user'&&Array.isArray(e.message?.content))for(const part of e.message.content)
      if(part.type==='tool_result')out.push({kind:'step',update:true,step:{id:part.tool_use_id,output:plain(part.content),...patch(e.tool_use_result),state:part.is_error?'failed':'done'}});
    if(e.type==='rate_limit_event'&&e.rate_limit_info?.status==='rejected')out.push({kind:'limit',resetsAt:Number(e.rate_limit_info.resetsAt||0)*1000});
    if(e.type==='result')out.push(e.is_error||e.subtype!=='success'?{kind:'error',message:e.result||e.errors?.join('\n')||e.subtype}:{kind:'final',text:e.result||'',sessionId:e.session_id});
  } else if(provider==='agy') {
    const s=e.step_update;
    if(e.event==='step_update'&&s?.step_type==='agent_response'&&s.text_delta)out.push({kind:'delta',text:s.text_delta});
    // The CLI (1.6.4) gives each step its number in the conversation, and the details of a tool once it knows them.
    if(e.event==='step_update'&&s?.step_type==='tool') {
      out.push({kind:'status',status:'working'});
      const {name=s.tool_name,parameters,output,error}=s.tool_info||{},found=s.step_index!=null&&name&&step(name.replace(/^default_api:/,''),parameters||{});
      const state=error||s.state==='ERROR'?'failed':s.state==='DONE'?'done':'running';
      if(found)out.push({kind:'step',step:{id:'agy-'+s.step_index,...found,title:found.title||words(name),state,...(state==='running'?{}:{output:output||error?.message||''})}});
    }
    if(e.event==='result')out.push(e.result?.status==='SUCCESS'?{kind:'final',text:e.result.response||'',sessionId:e.result.conversation_id}:{kind:'error',message:e.result?.error||e.result?.status||'Antigravity response error'});
  }
  return out;
}
module.exports={normalize};
