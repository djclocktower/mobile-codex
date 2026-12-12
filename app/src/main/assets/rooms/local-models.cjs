'use strict';
// Based on CodePet's loopback-only OpenAI-compatible model support.
// No credentials, redirects, tools, filesystem or remote host connections.
function localBaseUrl(value) {
  let u;
  try{u=new URL(value);}catch{throw new Error('Check the local server address.');}
  if(!['http:','https:'].includes(u.protocol)||!['localhost','127.0.0.1','[::1]'].includes(u.hostname)||
    u.username||u.password||u.search||u.hash||!['/','/v1','/v1/'].includes(u.pathname)||u.port==='0')
    throw new Error('Only localhost or loopback /v1 APIs are supported.');
  u.pathname='/v1';return u.href.replace(/\/$/,'');
}
function modelId(value){return typeof value==='string'&&value.trim()&&value.length<=256&&!/[\p{Cc}\p{Cf}]/u.test(value)?value.trim():'';}
async function jsonRequest(base,suffix,options,limit,signal,timeout,fetchImpl){
  const controller=new AbortController();
  const cancel=()=>controller.abort();
  if(signal?.aborted)cancel();else signal?.addEventListener('abort',cancel,{once:true});
  const timer=setTimeout(cancel,timeout);
  try{
    const res=await fetchImpl(localBaseUrl(base)+suffix,{...options,redirect:'error',signal:controller.signal});
    if(!res.ok){await res.body?.cancel();throw new Error('Local server HTTP '+res.status);}
    if(!res.body)throw new Error('The local server returned an empty response.');
    const chunks=[];let size=0;
    for await(const bytes of res.body){size+=bytes.length;if(size>limit){cancel();throw new Error('The local server response is too large.');}chunks.push(Buffer.from(bytes));}
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  }finally{clearTimeout(timer);signal?.removeEventListener('abort',cancel);}
}
async function listLocalModels(base,fetchImpl=fetch){
  const data=await jsonRequest(base,'/models',{method:'GET',headers:{Accept:'application/json'}},1024*1024,null,8000,fetchImpl);
  if(!Array.isArray(data?.data))throw new Error('The model list response has an invalid format.');
  return [...new Set(data.data.map(x=>modelId(x?.id)).filter(Boolean))].slice(0,200);
}
async function runLocalModel(profile,prompt,signal,fetchImpl=fetch){
  const model=modelId(profile?.model);
  if(!model||typeof prompt!=='string'||!prompt.trim()||prompt.length>200000)throw new Error('Check the local model and the chat input.');
  const data=await jsonRequest(profile.baseUrl,'/chat/completions',{method:'POST',headers:{'Content-Type':'application/json',Accept:'application/json'},
    body:JSON.stringify({model,stream:false,messages:[{role:'user',content:prompt}]})},8*1024*1024,signal,600000,fetchImpl);
  const text=data?.choices?.[0]?.message?.content;
  if(typeof text!=='string'||!text.trim()||text.length>1000000)throw new Error('The local model did not return a valid text reply.');
  return text;
}
module.exports={localBaseUrl,listLocalModels,runLocalModel};
