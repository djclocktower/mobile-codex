// A stand-in for GitHub on this computer: signing in with a code, the few addresses the app asks, and real
// Git over HTTP that only lets the right sign-in in. `seen` has every request with its Authorization header.
const {execFileSync,spawn}=require('node:child_process');
const fs=require('node:fs'),http=require('node:http'),path=require('node:path');
const TOKEN='ghp_'+'a1B2'.repeat(9);

async function start(root) {
  const seen=[],pulls=[],state={agreed:false,revoked:false,push:true,site:'',token:TOKEN,seen,pulls};
  const repos=[{full_name:'kim/weather',description:'Forecasts',private:true,default_branch:'main'},{full_name:'kim/notes',description:null,private:false,default_branch:'main'}];
  const bare=name=>path.join(root,name+'.git');
  const git=(cwd,...args)=>execFileSync('git',['-c','user.name=Kim','-c','user.email=kim@example.test',...args],{cwd,encoding:'utf8',env:{...process.env,GIT_CONFIG_GLOBAL:'/dev/null'},stdio:['ignore','pipe','pipe']});
  for(const {full_name:name} of repos) {
    fs.mkdirSync(bare(name),{recursive:true});git(bare(name),'init','-q','--bare','-b','main');git(bare(name),'config','http.receivepack','true');
    const work=path.join(root,'work',name);fs.mkdirSync(work,{recursive:true});git(work,'init','-q','-b','main');
    fs.writeFileSync(path.join(work,'README.md'),'# '+name+'\n');git(work,'add','.');git(work,'commit','-qm','Start');git(work,'push','-q',bare(name),'main','main:refs/heads/old-idea');
  }
  /** Someone else pushes a file to a branch. */
  state.elsewhere=(name,file,text,branch='main')=>{const work=path.join(root,'work',name);git(work,'fetch','-q',bare(name),branch);git(work,'checkout','-q','-B',branch,'FETCH_HEAD');fs.writeFileSync(path.join(work,file),text);git(work,'add','.');git(work,'commit','-qm','From elsewhere');git(work,'push','-q',bare(name),branch);};
  state.git=(name,...args)=>git(bare(name),...args).trim();
  const server=http.createServer(async(request,response)=>{
    const url=new URL(request.url,state.site),chunks=[];for await(const chunk of request)chunks.push(chunk);
    const body=Buffer.concat(chunks),auth=request.headers.authorization||'';seen.push({method:request.method,path:url.pathname,auth});
    const json=(status,value)=>{response.writeHead(status,{'Content-Type':'application/json'});response.end(JSON.stringify(value));};
    if(url.pathname==='/login/device/code')return json(200,{device_code:'device-1',user_code:'WDJB-MJHT',verification_uri:state.site+'/login/device',expires_in:900,interval:1});
    if(url.pathname==='/login/oauth/access_token')return json(200,state.agreed?{access_token:TOKEN,scope:'repo,workflow',token_type:'bearer'}:{error:'authorization_pending'});
    if(url.pathname.startsWith('/api/')) {
      const where=url.pathname.slice(4),signedIn=auth==='Bearer '+TOKEN&&!state.revoked;
      if(auth&&!signedIn)return json(401,{message:'Bad credentials'});
      if(where==='/user')return signedIn?json(200,{login:'kim',id:42,name:'Kim Park'}):json(401,{message:'Requires authentication'});
      if(where==='/user/repos')return json(200,url.searchParams.get('page')==='1'?repos.map(r=>({...r,archived:false,pushed_at:'2026-12-01T00:00:00Z'})):[]);
      const [,owner,repo,more]=/^\/repos\/([^/]+)\/([^/]+)(\/pulls)?$/.exec(where)||[],about=repos.find(r=>r.full_name.toLowerCase()===`${owner}/${repo}`.toLowerCase());
      if(!about||about.private&&!signedIn)return json(404,{message:'Not Found'});
      if(!more)return json(200,{...about,size:10,permissions:{push:state.push}});
      if(request.method==='GET')return json(200,pulls.filter(p=>p.repo===about.full_name&&'kim:'+p.head===url.searchParams.get('head')));
      const asked=JSON.parse(body),pull={repo:about.full_name,number:pulls.length+1,title:asked.title,body:asked.body,head:asked.head,base:asked.base,html_url:`https://github.example/${about.full_name}/pull/${pulls.length+1}`};
      pulls.push(pull);return json(201,pull);
    }
    // Git itself.
    const about=repos.find(r=>url.pathname.startsWith('/'+r.full_name+'.git/')),basic=auth==='Basic '+Buffer.from('x-access-token:'+TOKEN).toString('base64')&&!state.revoked;
    if(!about||(about.private||/receive-pack/.test(request.url))&&!basic){response.writeHead(401,{'WWW-Authenticate':'Basic realm="GitHub"'});return response.end();}
    const child=spawn('git',['http-backend'],{env:{PATH:process.env.PATH,GIT_PROJECT_ROOT:root,GIT_HTTP_EXPORT_ALL:'1',PATH_INFO:url.pathname,QUERY_STRING:url.search.slice(1),REQUEST_METHOD:request.method,CONTENT_TYPE:request.headers['content-type']||'',CONTENT_LENGTH:String(body.length),HTTP_CONTENT_ENCODING:request.headers['content-encoding']||'',GIT_PROTOCOL:request.headers['git-protocol']||'',REMOTE_USER:'kim'}});
    const out=[];child.stdout.on('data',part=>out.push(part));child.stdin.on('error',()=>{});child.stdin.end(body);
    child.once('close',()=>{const all=Buffer.concat(out),at=all.indexOf('\r\n\r\n'),headers=Object.fromEntries(all.subarray(0,at).toString().split('\r\n').map(row=>row.split(/: (.*)/s)));const status=parseInt(headers.Status)||200;delete headers.Status;response.writeHead(status,headers);response.end(all.subarray(at+4));});
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));state.site='http://127.0.0.1:'+server.address().port;
  state.close=()=>new Promise(resolve=>{server.closeAllConnections();server.close(resolve);});
  return state;
}
module.exports={start,TOKEN};
