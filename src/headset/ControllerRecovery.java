import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.channels.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.json.*;
import android.content.Context;
import android.net.MacAddress;
import android.net.wifi.p2p.*;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;

public final class ControllerRecovery implements WifiP2pManager.ActionListener {
    static File watchModule;
    static WifiP2pManager p2p;
    static WifiP2pManager.Channel channel;
    private final CountDownLatch done=new CountDownLatch(1);
    private volatile boolean removed;
    @Override public void onSuccess() { removed=true;done.countDown(); }
    @Override public void onFailure(int reason) { log("CONTROLLER_LINK_FAILED "+reason);done.countDown(); }
    static void log(String message) { System.out.println((System.nanoTime()/1_000_000L)+" "+message); }
    static final Pattern HEAD=Pattern.compile("^Frame: v\\d+, 6DoF,.*active: true$",Pattern.MULTILINE);
    static boolean savedRoomReady(String dump) throws Exception {
        if(!HEAD.matcher(dump).find())return false;
        for(String line:dump.split("\\n")) {
            if(!line.startsWith("{\"anchorLocalizationEdges\":"))continue;
            JSONObject data=new JSONObject(line);JSONArray anchors=data.getJSONArray("anchors");
            for(int i=0;i<anchors.length();i++) {
                JSONObject a=anchors.getJSONObject(i);
                if(!a.optBoolean("worldOrigin")||!a.optBoolean("persistent")||!a.optBoolean("registered")||!a.optBoolean("isTracked"))continue;
                JSONArray nodes=data.getJSONArray("l1Nodes");
                for(int j=0;j<nodes.length();j++) {
                    JSONObject node=nodes.getJSONObject(j);String root=node.optString("rootNodeUid");
                    if(node.optString("l1NodeUid").equals(a.optString("l1NodeUuid"))&&root.matches("[0-9a-f]{8}")&&!root.equals("00000000"))return true;
                }
            }
        }
        return false;
    }
    static int controllers(String dump) {
        int count=0;
        for(String line:dump.split("\\n"))if(line.contains("Tracking Level:")&&line.contains("InHand:"))count++;
        return count;
    }
    static boolean controllersReady(String dump) {
        for(String line:dump.split("\\n")) {
            if(!line.contains("Tracking Level:")||!line.contains("InHand:"))continue;
            if(!line.contains("Tracking Level: 6DOF (PosTracked=1, PosValid=1, OrientTracked=1, OrientValid=1)")||!line.contains("Valid: Yes"))return false;
        }
        return controllers(dump)==2;
    }
    static String command(String text) throws Exception {
        Process p=new ProcessBuilder("timeout","8","sh","-c",text).redirectErrorStream(true).start();
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        try(InputStream input=p.getInputStream()) {byte[] block=new byte[8192];int n;while((n=input.read(block))!=-1)data.write(block,0,n);}
        if(p.waitFor()!=0)throw new IOException("Controller recovery command failed: "+text);
        return new String(data.toByteArray(),StandardCharsets.UTF_8).trim();
    }
    // dumpsys hands services a pipe; killing it mid-dump makes trackingservice die from SIGPIPE.
    // A memfd never breaks, so a slow dump is abandoned without touching the service.
    static String dump(String service,long timeoutMs) throws Exception {
        IBinder binder=(IBinder)Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,service);
        if(binder==null)throw new IOException("Service unavailable: "+service);
        FileDescriptor fd=Os.memfd_create("qft-"+service+"-dump",0);
        boolean read=false;
        try {
            Exception[] failure=new Exception[1];
            Thread worker=new Thread(()->{try{binder.dump(fd,new String[0]);}catch(Exception error){failure[0]=error;}});
            worker.setDaemon(true);worker.start();worker.join(timeoutMs);
            if(worker.isAlive())return null;
            if(failure[0]!=null)throw new IOException("Service dump failed: "+service,failure[0]);
            Os.lseek(fd,0,OsConstants.SEEK_SET);
            read=true;
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            try(InputStream input=new FileInputStream(fd)) {byte[] block=new byte[8192];int n;while((n=input.read(block))!=-1)data.write(block,0,n);}
            return new String(data.toByteArray(),StandardCharsets.UTF_8).trim();
        } finally {
            if(!read)Os.close(fd);
        }
    }
    static String tracking() throws Exception {
        String text=dump("tracking",30_000);
        if(text==null)throw new IOException("Tracking dump timed out");
        return text;
    }
    static String pid(String name) throws Exception {
        String value=command("pidof "+name+" || true");
        if(!value.matches("[0-9]+"))throw new IOException("Missing or ambiguous process: "+name);
        return value;
    }
    static void sameService(String expected) throws Exception {
        if(watchModule!=null&&(!new File(watchModule,"module.prop").isFile()||new File(watchModule,"disable").exists()))
            throw new IOException("Controller recovery is disabled");
        if(!pid("trackingservice").equals(expected))throw new IOException("Tracking service changed during controller recovery");
    }
    // A controller on the headset's Wi-Fi link repeats its address and never restarts the handshake, while a manager
    // that restarted or lost the radio link waits for the first handshake message. Neither side gives up, so a
    // manager restart cannot help. Removing the controller from the link makes it start the handshake again.
    static int resetLinks() {
        try {
            if(channel==null) {
                if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
                Object thread=Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
                Context context=(Context)thread.getClass().getMethod("getSystemContext").invoke(thread);
                HandlerThread replies=new HandlerThread("controller-link");replies.setDaemon(true);replies.start();
                p2p=(WifiP2pManager)context.getSystemService(Context.WIFI_P2P_SERVICE);
                channel=p2p.initialize(context,replies.getLooper(),()->channel=null);
            }
            BlockingQueue<WifiP2pGroup[]> reply=new ArrayBlockingQueue<>(1);
            p2p.requestGroupInfo(channel,group->reply.offer(new WifiP2pGroup[]{group}));
            WifiP2pGroup[] found=reply.poll(5,TimeUnit.SECONDS);
            if(found==null||found[0]==null||!found[0].isGroupOwner())return 0;
            int count=0;
            for(WifiP2pDevice client:found[0].getClientList()) {
                ControllerRecovery result=new ControllerRecovery();
                p2p.removeClient(channel,MacAddress.fromString(client.deviceAddress),result);
                if(result.done.await(5,TimeUnit.SECONDS)&&result.removed)count++;
            }
            return count;
        } catch(Exception error) { log("CONTROLLER_LINK_FAILED "+error);return 0; }
    }
    static boolean recover() throws Exception {
        try(FileOutputStream file=new FileOutputStream("/data/local/tmp/qft-controller-repair.lock");FileLock lock=file.getChannel().tryLock()) {
            if(lock==null){log("CONTROLLER_RECOVERY_BUSY");return false;}
            return recoverLocked();
        }
    }
    static String serviceStamp(String pid) throws Exception {
        return pid+" "+command("awk '{print $22}' /proc/"+pid+"/stat")+" "+command("cat /proc/sys/kernel/random/boot_id");
    }
    static boolean recoverLocked() throws Exception {
        String expected=pid("trackingservice");long end=System.nanoTime()+60_000_000_000L;int stable=0;
        while(System.nanoTime()<end) {
            sameService(expected);
            stable=savedRoomReady(tracking())?stable+1:0;
            if(stable>=3)break;
            Thread.sleep(1000);
        }
        if(stable<3){log("CONTROLLER_ROOM_PENDING "+expected);return false;}
        log("CONTROLLER_ROOM_READY "+expected);
        // The manager's dump and its controller OTA check take the same two locks in opposite order, so a dump
        // can deadlock it and stop controllers from pairing. OTA transfers run outside those locks, so a dump
        // that stays blocked means the manager is deadlocked, and only the restart below frees it.
        String wifi=dump("cm_wifi",15_000);
        if(wifi==null)log("CONTROLLER_MANAGER_STUCK "+expected);
        else if(!wifi.contains("Any controller updating: false")){log("CONTROLLER_UPDATE_PENDING "+expected);return false;}
        // After a tracking restart the manager must restart too, so controllers import the saved-room origin.
        if(wifi!=null&&watchModule==null&&controllers(tracking())<2) {
            log("CONTROLLER_LINK_RESET "+resetLinks());
            if(waitForPair(expected,30,5,false)==2)return true;
        }
        String manager=pid("com.oculus.os.cm");
        if(!command("cat /proc/"+manager+"/cmdline").replace("\u0000", "").equals("com.oculus.os.cm"))throw new IOException("Controller manager identity changed");
        // Reconnect only after localization, so controllers import the saved-room origin.
        sameService(expected);command("kill -TERM "+manager);
        log("CONTROLLER_RECONNECT "+manager+" tracking="+expected);
        int seen=waitForPair(expected,75,10,true);
        if(seen==2)return true;
        if(seen<0)log("CONTROLLER_MISSING "+(-seen-1));
        throw new IOException("Controllers did not remain pose-valid");
    }
    // Returns 2 when both controllers stay pose-valid, -1 or -2 when zero or one controller is registered, else 0.
    static int waitForPair(String expected,int seconds,int required,boolean resetStuckLinks) throws Exception {
        long start=System.nanoTime(),nextReset=20;int stable=0,seen=0;
        while(System.nanoTime()-start<seconds*1_000_000_000L) {
            sameService(expected);
            String state=tracking();seen=controllers(state);
            stable=controllersReady(state)?stable+1:0;
            if(stable>=required) {
                try(FileOutputStream ready=new FileOutputStream("/data/local/tmp/qft-controller-recovery-ready")) {
                    ready.write(serviceStamp(expected).getBytes(StandardCharsets.UTF_8));
                }
                log("CONTROLLER_PAIR_VALID "+expected);return 2;
            }
            if(resetStuckLinks&&seen<2&&(System.nanoTime()-start)/1_000_000_000L>=nextReset) {
                log("CONTROLLER_LINK_RESET "+resetLinks());nextReset+=25;
            }
            Thread.sleep(1000);
        }
        return seen<2?-seen-1:0;
    }
    static void watch(File module) throws Exception {
        watchModule=module;
        if(!command("getprop ro.product.device").equals("seacliff"))throw new IOException("Unsupported headset");
        try(FileOutputStream file=new FileOutputStream("/data/local/tmp/qft-controller-recovery.lock");FileLock lock=file.getChannel().tryLock()) {
            if(lock==null)throw new IOException("Controller recovery is already running");
            String previous=command("pidof trackingservice || true");
            log("CONTROLLER_RECOVERY_ARMED "+previous);
            while(new File(module,"module.prop").isFile()&&!new File(module,"disable").exists()) {
                Thread.sleep(1000);
                String current=command("pidof trackingservice || true");
                if(!current.matches("[0-9]+")||current.equals(previous))continue;
                if(previous.isEmpty()){previous=current;continue;}
                try {
                    if(command("cat /data/local/tmp/qft-controller-recovery-ready 2>/dev/null || true").equals(serviceStamp(current))) {previous=current;continue;}
                    if(recover())previous=current;
                    else {log("CONTROLLER_RECOVERY_DEFERRED "+current);Thread.sleep(5000);}
                } catch(Exception error) {
                    previous=current;
                    log("CONTROLLER_RECOVERY_FAILED "+current+" "+error);
                }
            }
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length==2&&args[0].equals("--watch")){watch(new File(args[1]));return;}
        if(args.length!=0)throw new IllegalArgumentException("Unsupported controller recovery argument");
        if(!recover())throw new IOException("Controller recovery is waiting for the saved room or a firmware update");
    }
}
