package dev.mobilecodex.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.List;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;

/** The model, effort and speed the user chose for each agent; never touches account credentials. */
final class ProviderSettings {
    private static final List<String> PROVIDERS=List.of("codex","claude","agy");
    private final SharedPreferences prefs;
    ProviderSettings(Context context){prefs=context.getSharedPreferences("provider-defaults-v1",0);}
    private JSONObject defaults(){return parse(prefs.getString("defaults","{}"));}
    JSONObject preference(String provider){
        if(!PROVIDERS.contains(provider))throw new IllegalArgumentException("Unknown provider");
        JSONObject value=defaults().optJSONObject(provider);
        return value==null?obj("model","","effort","","fastMode",false):value;
    }
    void saveDefault(String provider,String model,String effort,boolean fast)throws Exception{
        JSONObject all=defaults();
        all.put(provider,preference(provider).put("model",bounded(model,256)).put("effort",bounded(effort,32)).put("fastMode",provider.equals("codex")&&fast));
        if(!prefs.edit().putString("defaults",all.toString()).commit())throw new IOException(t("Could not save settings."));
    }
    private static String bounded(String value,int max)throws IOException{
        String text=value.trim();
        if(text.length()>max||text.codePoints().anyMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT))
            throw new IOException(t("Invalid setting value."));
        return text;
    }
}
