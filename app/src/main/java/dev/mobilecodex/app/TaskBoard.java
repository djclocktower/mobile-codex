package dev.mobilecodex.app;

import java.util.*;
import org.json.*;
import static dev.mobilecodex.app.core.Json.obj;

/** Tasks live inside the original conversation. A running receipt is never automatically retried. */
final class TaskBoard {
    static JSONArray rows(JSONObject session){
        JSONArray list=session==null?null:session.optJSONArray("board");
        return list==null?new JSONArray():list;
    }
    static JSONObject find(JSONObject s,String id){
        JSONArray list=rows(s);
        for(int i=0;i<list.length();i++)if(id.equals(list.optJSONObject(i).optString("id")))return list.optJSONObject(i);
        return null;
    }
    static boolean armed(JSONObject s){
        JSONArray list=rows(s);
        for(int i=0;i<list.length();i++)if("queued".equals(list.optJSONObject(i).optString("status")))return true;
        return false;
    }
    static JSONObject due(JSONObject s,long now){
        JSONArray list=rows(s);
        for(int i=0;i<list.length();i++){
            JSONObject task=list.optJSONObject(i);
            if(!"queued".equals(task.optString("status"))||task.optLong("due")>now)continue;
            String dep=task.optString("after");
            JSONObject prior=find(s,dep);
            if(dep.isEmpty()||prior!=null&&prior.optLong("done")>0)return task;
        }
        return null;
    }
    static JSONObject add(JSONObject s,JSONObject args,String lock,long now)throws JSONException{
        JSONArray list=rows(s);
        String text=args.optString("text").trim(),after=args.optString("after");
        if(text.isEmpty()||text.length()>6000||list.length()>=100)throw new IllegalArgumentException("Enter a task of up to 6,000 characters. Limit 100 per chat.");
        if(!after.isEmpty()&&find(s,after)==null)throw new IllegalArgumentException("Missing dependency");
        int repeat=args.optInt("repeat");
        if(!Set.of(0,60,1440,10080).contains(repeat))throw new IllegalArgumentException("Invalid interval");
        JSONObject task=obj("id",UUID.randomUUID().toString(),"status",args.optBoolean("arm")?"queued":"draft","created",now,
            "text",text,"milestone",args.optString("milestone").strip(),"after",after,"due",Math.max(now,args.optLong("due")),
            "repeat",repeat,"retries",Math.max(0,Math.min(3,args.optInt("retries"))),"resumeQuota",args.optBoolean("resumeQuota"),
            "model",args.optString("model"),"effort",args.optString("effort"),"team",args.getJSONObject("team"),"lock",lock);
        list.put(task);s.put("board",list);return task;
    }
    static void change(JSONObject s,String id,String action,String lock,long now)throws JSONException {
        JSONObject task=find(s,id);if(task==null)throw new IllegalArgumentException("Unknown task");
        if(task.optString("status").equals("running"))throw new IllegalArgumentException("Stop the active run first.");
        switch(action){
            case "schedule" -> task.put("status","queued").put("lock",lock).put("attempt",0).put("note","");
            case "queue" -> task.put("status","queued").put("due",now).put("lock",lock).put("attempt",0).put("note","");
            case "pause" -> task.put("status","paused");
            case "done" -> task.put("status","completed").put("done",now);
            case "remove" -> {
                JSONArray list=rows(s),next=new JSONArray();
                for(int i=0;i<list.length();i++){
                    JSONObject other=list.getJSONObject(i);
                    if(id.equals(other.optString("after")))throw new IllegalArgumentException("Remove the dependent task first.");
                    if(!id.equals(other.optString("id")))next.put(other);
                }
                s.put("board",next);
            }
            default -> throw new IllegalArgumentException("Unknown task action");
        }
    }
    static void finish(JSONObject task,String status,String note,long now)throws JSONException{
        task.put("status",status).put("note",note).put("elapsed",Math.max(0,now-task.optLong("started",now)));
        if(status.equals("completed")){
            task.put("done",now).put("attempt",0);
            if(task.optInt("repeat")>0)task.put("status","queued").put("due",now+60000L*task.optInt("repeat"));
        }
    }
    static void retryBeforeDispatch(JSONObject task,String why,long now)throws JSONException{
        int attempt=task.optInt("attempt");
        if(attempt>=task.optInt("retries")){finish(task,"failed",why,now);return;}
        task.put("attempt",attempt+1).put("note",why).put("status","queued").put("due",now+(30000L<<attempt));
    }
    static void recover(JSONObject s)throws JSONException{
        JSONArray list=rows(s);
        for(int i=0;i<list.length();i++){
            JSONObject task=list.getJSONObject(i);
            if("running".equals(task.optString("status")))task.put("status","interrupted").put("note","Delivery uncertain. Inspect the checkpoint before retrying.");
        }
    }
}
