package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.content.*;
import android.content.pm.*;
import android.os.Build;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import dev.mobilecodex.app.core.UpdateCatalog;
import dev.mobilecodex.app.core.VerifiedDownload;
import static dev.mobilecodex.app.core.Json.*;

/** One app-owned operation at a time; network and APK hashing never occupy the model's work queue. */
final class AppUpdates {
    interface InstallResult { void complete(File apk, Exception error); }
    interface ReleaseSource { JSONArray read(String repository) throws Exception; }
    private static final String OFFICIAL_REPOSITORY="djclocktower/mobile-codex";
    private static final long AUTO_INTERVAL=TimeUnit.HOURS.toMillis(6);
    private final Context context;
    private final SharedPreferences prefs;
    private final File directory;
    private final Consumer<JSONObject> listener;
    private final ReleaseSource releases;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled=new AtomicBoolean();
    private volatile HttpURLConnection connection;
    private JSONObject candidate;
    private String status="idle", message=t("Official updates are checked when you open the app.");
    private boolean busy, ready;
    private long received, revision;
    AppUpdates(Context context, Consumer<JSONObject> listener) {
        this(context,listener,null);
    }
    AppUpdates(Context context, Consumer<JSONObject> listener, ReleaseSource releases) {
        this.context=context.getApplicationContext();this.listener=listener;prefs=context.getSharedPreferences("app-updates",0);directory=new File(context.getCacheDir(),"app-updates");
        this.releases=releases!=null?releases:repo->new JSONArray(new String(readSmall("https://api.github.com/repos/"+repo+"/releases?per_page=20"),StandardCharsets.UTF_8));
        File[] partials=directory.listFiles((dir,name)->name.endsWith(".part"));
        if(partials!=null && partials.length>0){for(File partial:partials)partial.delete();message=t("The previous download was interrupted. Check for updates again.");}
        try {
            String saved=prefs.getString("downloaded","");
            if(saved.isEmpty() && OFFICIAL_REPOSITORY.equals(repository()))saved=prefs.getString("checkedCandidate","");
            if(!saved.isEmpty()) {
                JSONObject data=parse(saved);
                if(data.optString("sha256").matches("[a-f0-9]{64}") && data.optString("repository").equals(repository()) && UpdateCatalog.compare(data.getString("versionName"),installed().versionName)>0) {
                    candidate=data;ready=apk().isFile() && apk().length()==data.getLong("size");
                    if(ready){status="ready";message=t("A downloaded APK is available. It will be verified again before installation.");}
                    else{status="available";message=t("A new version is available to download.");}
                }
            }
        } catch(Exception ignored){candidate=null;ready=false;}
    }
    private PackageInfo installed() throws PackageManager.NameNotFoundException { return context.getPackageManager().getPackageInfo(context.getPackageName(),PackageManager.GET_SIGNING_CERTIFICATES); }
    private String repository(){return prefs.getString("repository",OFFICIAL_REPOSITORY);}
    private File apk(){return new File(directory,candidate.optString("sha256")+".apk");}
    synchronized JSONObject snapshot() {
        String version="";long code=0;try{PackageInfo current=installed();version=current.versionName;code=current.getLongVersionCode();}catch(Exception ignored){}
        boolean available=false;try{available=candidate!=null && UpdateCatalog.compare(candidate.getString("versionName"),version)>0;}catch(Exception ignored){}
        String[] downloads=directory.list((dir,name)->name.endsWith(".apk"));
        return obj("hasDownload",downloads!=null && downloads.length>0,"revision",revision,"available",available,"status",status,"message",t(message),"busy",busy,"ready",ready,"received",received,"candidate",candidate==null?JSONObject.NULL:parse(candidate.toString()),"repository",repository(),"prereleases",prefs.getBoolean("prereleases",true),"versionName",version,"versionCode",code,"canInstall",context.getPackageManager().canRequestPackageInstalls(),"canCancel",busy && !status.equals("installing"));
    }
    private synchronized void changed(){revision++;listener.accept(snapshot());}
    private void idle() throws IOException{if(busy)throw new IOException(t("An update operation is in progress. Finish or cancel it before trying again."));}
    synchronized void configure(String repo,boolean prereleases)throws Exception{
        idle();repo=UpdateCatalog.repository(repo);
        if(repo.equals(repository()) && prereleases==prefs.getBoolean("prereleases",true))return;
        prefs.edit().putString("repository",repo).putBoolean("prereleases",prereleases).remove("downloaded").remove("checkedCandidate").remove("autoCheckAt").remove("autoDownloadAt").apply();candidate=null;ready=false;status="idle";message=t("Distribution settings saved. Check for updates.");changed();
    }
    private synchronized void begin(String phase,String text)throws Exception{idle();cancelled.set(false);busy=true;status=phase;message=text;received=0;changed();}
    private synchronized void failed(Exception error){busy=false;status=cancelled.get()?"cancelled":"error";message=cancelled.get()?t("Update operation cancelled."):error.getMessage()==null?t("Update processing failed. Please try again."):error.getMessage();changed();}
    private void checkCancelled()throws IOException{if(cancelled.get())throw new IOException(t("Cancelled"));}
    private static boolean due(long now,long last){return last<=0 || now<last || now-last>=AUTO_INTERVAL;}
    private ConnectivityManager connectivity(){return context.getSystemService(ConnectivityManager.class);}
    static boolean wifi(NetworkCapabilities c){return c!=null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);}
    private Network wifiNetwork(){
        ConnectivityManager cm=connectivity();if(cm==null)return null;
        Network network=cm.getActiveNetwork();return network!=null && wifi(cm.getNetworkCapabilities(network))?network:null;
    }
    private void requireWifi(Network network)throws IOException{
        if(network==null)return;
        ConnectivityManager cm=connectivity();
        if(cm==null || !wifi(cm.getNetworkCapabilities(network)))throw new IOException(t("Reconnect to Wi-Fi to download the update."));
    }
    synchronized void checkAutomatically(){
        if(busy || ready || worker.isShutdown() || !OFFICIAL_REPOSITORY.equals(repository()))return;
        long now=System.currentTimeMillis();
        long last=prefs.getLong("autoCheckAt",0);
        try{
            // A cellular lookup can surface a release, but may not download its APK.
            // If Wi-Fi is connected later, reuse the recent candidate.
            if(!due(now,last)){
                if(status.equals("available"))startAutomaticDownload(now);
                return;
            }
            prefs.edit().putLong("autoCheckAt",now).apply();
            check(true);
        }catch(Exception error){failed(error);}
    }
    private boolean startAutomaticDownload(long now)throws Exception{
        if(busy || ready || candidate==null || !OFFICIAL_REPOSITORY.equals(repository()) || !due(now,prefs.getLong("autoDownloadAt",0)))return false;
        Network network=wifiNetwork();if(network==null)return false;
        prefs.edit().putLong("autoDownloadAt",now).apply();
        download(candidate.getString("sha256"),network);
        return true;
    }
    synchronized void check()throws Exception{check(false);}
    private synchronized void check(boolean automatic)throws Exception{
        idle();ready=false;candidate=null;
        begin("checking",t("Checking for a new version…"));
        final String repo=repository();final boolean pre=prefs.getBoolean("prereleases",true);
        worker.execute(()->{try{
            JSONObject found=UpdateCatalog.latest(releases.read(repo),repo,pre);checkCancelled();
            synchronized(this){
                checkCancelled();busy=false;candidate=found;
                if(OFFICIAL_REPOSITORY.equals(repo)){
                    SharedPreferences.Editor editor=prefs.edit();
                    if(found!=null && UpdateCatalog.compare(found.getString("versionName"),installed().versionName)>0)
                        editor.putString("checkedCandidate",found.toString());
                    else editor.remove("checkedCandidate");
                    editor.apply();
                }
                if(found==null){status="unavailable";message=t("No installable release found. An ARM64 APK and GitHub SHA-256 metadata are required.");}
                else if(UpdateCatalog.compare(found.getString("versionName"),installed().versionName)<=0){status="upToDate";message=t("The installed app is as new as or newer than the public release found.");}
                else if(apk().isFile() && apk().length()==found.getLong("size")){ready=true;status="ready";message=t("A downloaded APK is available. It will be verified again before installation.");}
                else{status="available";message=t("A new version is available to download.");}
                if(automatic && status.equals("available") && startAutomaticDownload(System.currentTimeMillis()))return;
                changed();
            }
        }catch(Exception error){failed(error);}finally{HttpURLConnection c=connection;if(c!=null)c.disconnect();connection=null;}});
    }
    private void requireCandidate(String sha256)throws IOException{if(candidate==null || !candidate.optString("sha256").equals(sha256))throw new IOException(t("Update information changed. Check again."));}
    synchronized void download(String sha256)throws Exception{download(sha256,null);}
    private synchronized void download(String sha256,Network network)throws Exception{
        idle();requireCandidate(sha256);if(candidate==null || UpdateCatalog.compare(candidate.getString("versionName"),installed().versionName)<=0)throw new IOException(t("Check for a new version first."));
        final JSONObject selected=parse(candidate.toString());begin("downloading",t("Downloading update…"));ready=false;
        worker.execute(()->{File partial=new File(directory,UUID.randomUUID()+".part");try{
            directory.mkdirs();long size=selected.getLong("size");if(directory.getUsableSpace()<size+32L*1024*1024)throw new IOException(t("Not enough download space. Free up storage."));
            HttpURLConnection request=open(selected.getString("url"),network);long announced=request.getContentLengthLong();if(announced>=0 && announced!=size)throw new IOException(t("APK size does not match the release metadata."));
            long count;long[] last={0};
            try(InputStream input=request.getInputStream();OutputStream output=new FileOutputStream(partial)){
                count=VerifiedDownload.copy(input,output,size,selected.getString("sha256"),cancelled::get,bytes->{
                    if(System.currentTimeMillis()-last[0]>=250){synchronized(this){received=bytes;changed();}last[0]=System.currentTimeMillis();}
                });
            }finally{request.disconnect();connection=null;}
            synchronized(this){status="verifying";message=t("Checking APK version and signature…");received=count;changed();}
            verify(partial,selected);checkCancelled();requireWifi(network);File destination=new File(directory,selected.getString("sha256")+".apk");Files.move(partial.toPath(),destination.toPath(),StandardCopyOption.REPLACE_EXISTING);
            prefs.edit().putString("downloaded",selected.toString()).apply();
            synchronized(this){busy=false;ready=true;status="ready";message=t("Verification complete. Tap Install to open Android's confirmation screen.");changed();}
        }catch(Exception error){failed(error);}finally{partial.delete();HttpURLConnection c=connection;if(c!=null)c.disconnect();connection=null;}});
    }
    synchronized void cancel(){if(busy && !status.equals("installing")){prefs.edit().putLong("autoCheckAt",System.currentTimeMillis()).putLong("autoDownloadAt",System.currentTimeMillis()).apply();cancelled.set(true);HttpURLConnection c=connection;if(c!=null)c.disconnect();message=t("Cancelling…");changed();}}
    synchronized void clear()throws Exception{
        idle();File[] files=directory.listFiles();if(files!=null)for(File file:files)if(file.getName().matches("[a-f0-9-]+\\.(apk|part)")&&!file.delete())throw new IOException(t("Could not delete the downloaded file."));
        prefs.edit().remove("downloaded").putLong("autoCheckAt",System.currentTimeMillis()).putLong("autoDownloadAt",System.currentTimeMillis()).apply();ready=false;status=candidate==null?"idle":"available";message=t("Downloaded update deleted.");changed();
    }
    synchronized void prepareInstall(String sha256,InstallResult result)throws Exception{
        idle();requireCandidate(sha256);if(!ready||candidate==null)throw new IOException(t("Download the APK first."));
        final JSONObject selected=parse(candidate.toString());final File file=apk();begin("verifying",t("Verifying the APK again before installation…"));
        worker.execute(()->{try{
            if(!file.isFile()||file.length()!=selected.getLong("size"))throw new IOException(t("The downloaded APK is missing. Download it again."));
            try(InputStream input=new FileInputStream(file)){
                VerifiedDownload.copy(input,new OutputStream(){public void write(int value){} public void write(byte[] bytes,int offset,int length){}},selected.getLong("size"),selected.getString("sha256"),cancelled::get,bytes->{});
            }
            verify(file,selected);checkCancelled();synchronized(this){status="installing";message=t("Confirm in the Android installer.");changed();}result.complete(file,null);
        }catch(Exception error){synchronized(this){ready=false;}failed(error);result.complete(null,error);}});
    }
    synchronized void installEnded(){if(status.equals("installing")){busy=false;status="ready";message=t("The installer was closed. Check the current app version.");changed();}}
    private void verify(File file,JSONObject selected)throws Exception{
        PackageManager manager=context.getPackageManager();PackageInfo current=installed(),next=manager.getPackageArchiveInfo(file.getAbsolutePath(),PackageManager.GET_SIGNING_CERTIFICATES);
        if(next==null||next.applicationInfo==null||next.signingInfo==null||current.signingInfo==null)throw new IOException(t("Could not read APK package or signature information."));
        Set<String> history=next.signingInfo.hasMultipleSigners()?Set.of():certificates(next.signingInfo.getSigningCertificateHistory());
        UpdateCatalog.identity(context.getPackageName(),current.getLongVersionCode(),next.packageName,next.getLongVersionCode(),selected.getString("versionName"),next.versionName,next.applicationInfo.minSdkVersion,Build.VERSION.SDK_INT,UpdateCatalog.compatibleSigners(certificates(current.signingInfo.getApkContentsSigners()),certificates(next.signingInfo.getApkContentsSigners()),history));
    }
    private static Set<String> certificates(Signature[] signatures)throws Exception{Set<String> result=new HashSet<>();if(signatures!=null)for(Signature signature:signatures)result.add(hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())));return result;}
    private static String hex(byte[] bytes){StringBuilder out=new StringBuilder();for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));return out.toString();}
    private byte[] readSmall(String url)throws Exception{
        HttpURLConnection request=open(url);try(InputStream input=request.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] block=new byte[8192];int n;while((n=input.read(block))!=-1){checkCancelled();if(out.size()+n>2*1024*1024)throw new IOException(t("Release response is too large."));out.write(block,0,n);}return out.toByteArray();
        }finally{request.disconnect();connection=null;}
    }
    private HttpURLConnection open(String raw)throws Exception{return open(raw,null);}
    private HttpURLConnection open(String raw,Network network)throws Exception{
        URL url=new URL(raw);
        for(int redirect=0;redirect<6;redirect++){
            checkCancelled();requireWifi(network);validateHost(url);
            // A Wi-Fi-bound socket never silently moves this APK transfer onto mobile data.
            HttpURLConnection request=(HttpURLConnection)(network==null?url.openConnection():network.openConnection(url));connection=request;request.setInstanceFollowRedirects(false);request.setConnectTimeout(15000);request.setReadTimeout(30000);request.setRequestProperty("User-Agent","Mobile-Codex-Android-Updater");request.setRequestProperty("Accept",url.getHost().equals("api.github.com")?"application/vnd.github+json":"application/octet-stream");
            int code=request.getResponseCode();
            if(code>=300&&code<400){String location=request.getHeaderField("Location");request.disconnect();if(location==null)throw new IOException(t("Invalid download redirect response."));url=new URL(url,location);continue;}
            if(code!=200){request.disconnect();throw new IOException(code==403||code==429?t("GitHub rate limit reached or access denied. Wait a while and try again."):code==404?t("Public repository or release asset not found."):t("Update server error (")+code+")");}
            return request;
        }
        throw new IOException(t("Too many download redirects."));
    }
    static void validateHost(URL url)throws IOException{
        if(!url.getProtocol().equals("https")||url.getUserInfo()!=null||(url.getPort()!=-1&&url.getPort()!=443)||!Set.of("api.github.com","github.com","release-assets.githubusercontent.com","objects.githubusercontent.com","github-releases.githubusercontent.com").contains(url.getHost()))throw new IOException(t("This update URL is not allowed."));
    }
    void shutdown(){cancel();worker.shutdownNow();}
}
