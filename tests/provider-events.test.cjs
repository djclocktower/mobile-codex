const {test}=require('node:test');
const assert=require('node:assert/strict');
const {normalize}=require('../app/src/main/assets/rooms/provider-events.cjs');
const use=(name,input,id='t1')=>normalize('claude',{type:'assistant',message:{content:[{type:'tool_use',id,name,input}]}})[0]?.step;
const result=(fields,toolUseResult)=>normalize('claude',{type:'user',message:{content:[{type:'tool_result',tool_use_id:'t1',...fields}]},tool_use_result:toolUseResult})[0];
const agy=step_update=>normalize('agy',{event:'step_update',step_update});

test('Claude tools are named after what they touch, never after the tool',()=>{
 assert.deepEqual(use('Bash',{command:'npm test',description:'Run tests'}),{id:'t1',kind:'command',title:'npm test',state:'running'});
 assert.deepEqual(use('Read',{file_path:'src/app.js',limit:20}),{id:'t1',kind:'read',title:'src/app.js',path:'src/app.js',state:'running'});
 for(const [name,input,kind,title] of [
  ['Grep',{pattern:'TODO',path:'src'},'search','TODO'],['Glob',{pattern:'**/*.ts'},'search','**/*.ts'],['LS',{path:'src'},'list','src'],
  ['WebFetch',{url:'https://example.com/a',prompt:'read it'},'web','https://example.com/a'],['WebSearch',{query:'maplibre'},'web','maplibre'],
  ['Task',{description:'Look for bugs',prompt:'…'},'tool','Look for bugs'],['mcp__github__create_issue',{title:'x'},'tool','Create issue (github)'],['ExitPlanMode',{},'tool','Exit plan mode'],
 ])assert.deepEqual([use(name,input).kind,use(name,input).title],[kind,title]);
});
test('the tools the app runs itself are not reported twice',()=>{
 for(const name of ['mcp__mobile__mobile_exec','mcp__attachments__read_attached_images','TodoWrite'])assert.equal(use(name,{command:'x'}),undefined);
});
test('edits carry a unified diff, first as asked and then as made',()=>{
 assert.equal(use('Edit',{file_path:'a.js',old_string:'let a\nlet b',new_string:'let c'}).diff,'--- a/a.js\n+++ b/a.js\n@@ -1,2 +1,1 @@\n-let a\n-let b\n+let c\n');
 assert.equal(use('Write',{file_path:'n.txt',content:'one\ntwo\n'}).diff,'--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,2 @@\n+one\n+two\n');
 assert.equal(use('MultiEdit',{file_path:'a',edits:[{old_string:'1',new_string:'2'},{old_string:'3',new_string:'4'}]}).diff,'--- a/a\n+++ b/a\n@@ -1,1 +1,1 @@\n-1\n+2\n@@ -1,1 +1,1 @@\n-3\n+4\n');
 const made=result({content:'The file was updated.'},{filePath:'a.js',structuredPatch:[{oldStart:7,oldLines:3,newStart:7,newLines:2,lines:[' x','-let a','-let b','+let c']}]});
 assert.equal(made.update,true);assert.equal(made.step.diff,'--- a/a.js\n+++ b/a.js\n@@ -7,3 +7,2 @@\n x\n-let a\n-let b\n+let c\n');
 assert.equal(result({content:'ok'},{type:'create',filePath:'n.txt',content:'one',structuredPatch:[]}).step.kind,'create');
});
test('results tell success from failure and keep their text',()=>{
 assert.deepEqual(result({content:[{type:'text',text:'1 failing'}],is_error:true}),{kind:'step',update:true,step:{id:'t1',output:'1 failing',state:'failed'}});
 assert.equal(result({content:'fine'},'plain text result').step.state,'done');
});
const tool=(name,parameters,state='ACTIVE',more={})=>agy({step_index:4,state,step_type:'tool',tool_name:name,tool_info:{name,parameters,...more}}).at(-1).step;
test('Gemini steps are mapped as the CLI reports them',()=>{
 assert.deepEqual(tool('search_web',{query:'weather'}),{id:'agy-4',kind:'web',title:'weather',state:'running'});
 assert.deepEqual(tool('search_web',{query:'weather'},'DONE',{output:'Sunny'}),{id:'agy-4',kind:'web',title:'weather',state:'done',output:'Sunny'});
 assert.deepEqual(tool('run_command',{CommandLine:'npm test'},'ERROR',{error:{type:'TOOL_ERROR',message:'exit status 1'}}),{id:'agy-4',kind:'command',title:'npm test',state:'failed',output:'exit status 1'});
 for(const [name,input,kind,title] of [
  ['view_file',{AbsolutePath:'/w/a.js'},'read','/w/a.js'],['list_dir',{DirectoryPath:'/w'},'list','/w'],['grep_search',{Query:'TODO',SearchPath:'/w'},'search','TODO'],
  ['find_by_name',{Pattern:'*.ts',SearchDirectory:'/w'},'search','*.ts'],['read_url_content',{Url:'https://example.com'},'web','https://example.com'],
  ['write_to_file',{TargetFile:'/w/n.txt'},'edit','/w/n.txt'],['replace_file_content',{TargetFile:'/w/n.txt'},'edit','/w/n.txt'],['edit_file',{Path:'/w/n.txt'},'edit','/w/n.txt'],
  ['call_mcp_tool',{ServerName:'github',ToolName:'create_issue'},'tool','Create issue (github)'],['generate_image',{Prompt:'a cat'},'tool','Generate image'],
 ]){const step=tool(name,input);assert.deepEqual([step.kind,step.title,step.diff||''],[kind,title,''],name);}
});
test('an unknown Gemini tool is still shown, also before its details are known',()=>{
 assert.deepEqual(agy({step_index:7,state:'ACTIVE',step_type:'tool',tool_name:'run_command'}).at(-1).step,{id:'agy-7',kind:'command',title:'Run command',state:'running'});
 assert.deepEqual([tool('future_tool',{a:1}).kind,tool('future_tool',{a:1}).title],['tool','Future tool']);
});
test('Gemini steps that are the app\'s own or no tools at all are left out',()=>{
 for(const [name,parameters] of [['mcp_mobile_mobile_exec',{command:'ls'}],['call_mcp_tool',{ServerName:'mobile',ToolName:'mobile_exec'}],['mobile_exec',{}],['',{}]])
  assert.deepEqual(agy({step_index:6,state:'ACTIVE',step_type:'tool',tool_info:{name,parameters}}),[{kind:'status',status:'working'}]);
 for(const step_type of ['user_input','system_message','finish','unknown'])assert.deepEqual(agy({step_index:1,state:'DONE',step_type}),[]);
});
