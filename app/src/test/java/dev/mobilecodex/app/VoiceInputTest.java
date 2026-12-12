package dev.mobilecodex.app;

import android.app.*;
import android.content.*;
import android.speech.RecognizerIntent;
import android.view.ViewGroup;
import android.widget.*;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=29,application=Application.class)
public class VoiceInputTest {
    private Context context;
    @Before public void setup(){context=RuntimeEnvironment.getApplication();}
    @After public void cleanup(){VoiceInput.release(context,"request");VoiceInput.release(context,"other");}
    private JSONObject request(){return obj("origin","main","receiptId","request","scope","project/thread","original","old draft","start",0,"end",3);}
    @Test public void recognizerUsesDeviceLanguageAndOnlyReturnsRecognizedText(){
        Intent intent=VoiceInputActivity.recognitionIntent(Locale.US);
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH,intent.getAction());
        assertEquals("en-US",intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE));
        assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL));
        Intent result=new Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS,new ArrayList<>(Arrays.asList("", " new request ", "other result")));
        assertEquals("new request",VoiceInputActivity.recognizedText(Activity.RESULT_OK,result));
        assertEquals("",VoiceInputActivity.recognizedText(Activity.RESULT_CANCELED,result));
        assertEquals("",VoiceInputActivity.recognizedText(Activity.RESULT_OK,null));
    }
    @Test public void receiptsPersistScopeAndCannotBeAcknowledgedByOtherComposer()throws Exception{
        VoiceInput.activate(context,"request");VoiceInput.complete(context,request(),"voice request","");
        assertFalse(VoiceInput.active());JSONObject result=VoiceInput.pending(context,"main").getJSONObject(0);
        assertEquals("project/thread",result.getString("scope"));assertEquals("voice request",result.getString("text"));assertEquals(0,VoiceInput.pending(context,"floating").length());
        VoiceInput.acknowledge(context,"floating","request");assertEquals(1,VoiceInput.pending(context,"main").length());
        VoiceInput.acknowledge(context,"main","request");assertEquals(0,VoiceInput.pending(context,"main").length());
    }
    @Test public void selectionIsReplacedOnlyWhenOriginalDraftIsUnchanged()throws Exception{
        JSONObject result=request().put("text","fresh");assertEquals("fresh draft",VoiceInput.merge("old draft",result));
        assertEquals("other edit\nfresh",VoiceInput.merge("other edit",result));
        result.put("text","");assertEquals("other edit",VoiceInput.merge("other edit",result));
    }
    @Test public void activeRecognitionBlocksPhoneActionsAndDuplicateStart()throws Exception{
        VoiceInput.activate(context,"request");
        assertThrows(java.io.IOException.class,()->VoiceInput.start(context,"main",obj("scope","p")));
        PhoneUseService service=Robolectric.buildService(PhoneUseService.class).create().get();
        var guard=PhoneUseService.class.getDeclaredMethod("requireAutomationView");guard.setAccessible(true);
        assertThrows(java.lang.reflect.InvocationTargetException.class,()->guard.invoke(service));
        VoiceInput.release(context,"other");assertTrue(VoiceInput.active());
        VoiceInput.release(context,"request");guard.invoke(service);service.onDestroy();
    }
    @Test public void activityResultStoresReceiptBeforeFinishingAndRecreationDoesNotRelaunch()throws Exception{
        Intent intent=new Intent(context,VoiceInputActivity.class).putExtra("request",request().toString());
        var controller=Robolectric.buildActivity(VoiceInputActivity.class,intent).setup();
        var activity=controller.get();assertNotNull(Shadows.shadowOf(activity).getNextStartedActivityForResult());
        controller.recreate();activity=controller.get();assertNull(Shadows.shadowOf(activity).getNextStartedActivityForResult());
        Intent result=new Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS,new ArrayList<>(List.of("dictation")));
        activity.onActivityResult(81,Activity.RESULT_OK,result);
        assertTrue(activity.isFinishing());assertEquals("dictation",VoiceInput.pending(context,"main").getJSONObject(0).getString("text"));
        controller.pause().stop().destroy();
    }
    @Test public void voiceInstructionsUseCompactDpPaddingInsideAScrollView()throws Exception{
        Intent intent=new Intent(context,VoiceInputActivity.class).putExtra("request",request().toString());
        var controller=Robolectric.buildActivity(VoiceInputActivity.class,intent).setup();var activity=controller.get();
        ViewGroup content=activity.findViewById(android.R.id.content);assertTrue(content.getChildAt(0) instanceof ScrollView);
        LinearLayout panel=(LinearLayout)((ScrollView)content.getChildAt(0)).getChildAt(0);
        float density=activity.getResources().getDisplayMetrics().density;
        assertEquals(Math.round(12*density),panel.getPaddingLeft());assertEquals(Math.round(8*density),panel.getPaddingTop());
        controller.pause().stop().destroy();
    }
}
