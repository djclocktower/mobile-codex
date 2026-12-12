package dev.mobilecodex.app;

import java.util.*;
import org.json.*;
import static dev.mobilecodex.app.core.Json.obj;

/** Smooth weighted round robin with per-conversation credits and quota exclusions. */
final class Workload {
    static final List<String> IDS=List.of("claude","codex","gemini");
    static JSONObject next(JSONObject settings,JSONObject previous,Set<String> eligible) throws JSONException {
        JSONObject weights=settings.optJSONObject("weights");
        if(weights==null)weights=obj("claude",60,"codex",20,"gemini",20);
        int total=0,sum=0,best=Integer.MIN_VALUE;
        String chosen="";
        JSONObject credits=obj();
        String signature=weights.toString();
        boolean same=previous!=null && signature.equals(previous.optString("weights"));
        for(String id:IDS) {
            int w=weights.optInt(id,0);
            if(w<0||w>100)throw new IllegalArgumentException("Invalid workload share");
            sum+=w;
            if(!eligible.contains(id)||w==0)continue;
            total+=w;
            int value=w+(same?previous.optInt(id):0);
            credits.put(id,value);
            if(value>best){chosen=id;best=value;}
        }
        if(sum!=100)throw new IllegalArgumentException("Workload shares must add to 100%.");
        if(total==0)throw new IllegalArgumentException("No invited agent fits this split and usage threshold. Check Team or adjust the split.");
        return credits.put(chosen,best-total).put("chosen",chosen).put("weights",signature);
    }
    static String effort(String profile,String current,JSONArray allowed) {
        if(allowed==null||allowed.length()==0)return current;
        List<String> values=new ArrayList<>();
        for(int i=0;i<allowed.length();i++) {
            JSONObject row=allowed.optJSONObject(i);
            values.add(row==null?allowed.optString(i):row.optString("reasoningEffort"));
        }
        List<String> order=switch(profile) {
            case "economy" -> List.of("minimal","low","medium");
            case "speed" -> List.of("low","medium","minimal");
            case "deep" -> List.of("ultra","max","xhigh","high","medium");
            default -> List.of();
        };
        for(String value:order)if(values.contains(value))return value;
        return current;
    }
}
