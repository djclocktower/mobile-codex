package android.content;

import java.util.HashMap;
import java.util.Map;

/** A named bag of string extras; the PC host reads it directly instead of dispatching it. */
public class Intent {
    private final Class<?> target;
    private String action;
    private final Map<String, String> extras = new HashMap<>();
    public Intent(Context context, Class<?> target) { this.target = target; }
    public Class<?> getTarget() { return target; }
    public Intent setAction(String value) { action = value; return this; }
    public String getAction() { return action; }
    public Intent putExtra(String name, String value) { extras.put(name, value); return this; }
    public String getStringExtra(String name) { return extras.get(name); }
}
