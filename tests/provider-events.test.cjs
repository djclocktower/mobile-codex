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
test('Gemini steps are mapped when it says which tool ran',()=>{
 assert.deepEqual(agy({step_type:'tool',step_id:4,tool_name:'search_web',arguments:{query:'weather'},status:'running'}).at(-1),{kind:'step',step:{id:'agy-4',kind:'web',title:'weather',state:'running'}});
 assert.deepEqual(agy({step_type:'tool',step_id:4,tool_name:'search_web',arguments:{query:'weather'},status:'completed',output:'Sunny'}).at(-1).step,{id:'agy-4',kind:'web',title:'weather',state:'done',output:'Sunny'});
 assert.equal(agy({step_type:'tool',step_id:5,tool_name:'run_command',arguments:{CommandLine:'ls'},status:'failed'}).at(-1).step.state,'failed');
 for(const s of [{step_type:'tool'},{step_type:'tool',step_id:6,tool_name:'mobile_exec',arguments:{command:'ls'}}])assert.deepEqual(agy(s),[{kind:'status',status:'working'}]);
 assert.deepEqual(agy({step_type:'thinking',text_delta:'Hmm'}),[{kind:'thinking',text:'Hmm'}]);
});
