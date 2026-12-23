import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.os.*;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.XposedBridge;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;

/** Production scan -> defer/display -> late client callback, without rewriting its decisions. */
public final class LidIntentRegression {
    static final String TYPE="me.hyperpods.bridge.xposed.AirPodsLidTrigger";
    static final String ADDRESS="11:22:33:44:55:66", RPA="70:81:94:0D:FB:AA";
    static int checks;
    static Object trigger;
    static Method scan, unlock, client, destroy;
    static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("LID_INTENT PASS "+name);}
    public static class Ctx extends AuditContext {
        final FastConnectIslandRegression.FixtureContext services=new FastConnectIslandRegression.FixtureContext();
        Helper helper;
        int deviceState;
        boolean cachedAvailable=true;
        // The trace writer and the foreground opening may create different preference stores concurrently.
        final Map<String,SettingsReportRegression.Preferences> preferences = new java.util.concurrent.ConcurrentHashMap<>();
        Ctx(){super(null);}
        public Helper getCachedDevice(BluetoothDevice device){return cachedAvailable?helper:null;}
        public int getDeviceConnectState(Helper device){return deviceState;}
        public int getHFPConnectState(BluetoothDevice device){return 0;}
        @Override public <T>T getSystemService(Class<T> type){return services.getSystemService(type);}
        @Override public ContentResolver getContentResolver(){return services.getContentResolver();}
        @Override public Context getApplicationContext(){return this;}
        @Override public void sendBroadcast(Intent intent){SupportFixture.receive(intent);}
        @Override public SharedPreferences getSharedPreferences(String name,int mode){
            SettingsReportRegression.Preferences prefs=preferences.computeIfAbsent(name,key->new SettingsReportRegression.Preferences());
            if(name.equals("AirpodsModel"))prefs.values.putIfAbsent(ADDRESS+"-type","2420");
            return prefs.api;
        }
    }
    public static class Helper {
        final WeakReference<Context> mFastConnectService;
        final Handler mHandler=new Handler(Looper.getMainLooper());
        boolean mIsShowFastConnectDialog;
        Object mClientCallBackForAirPods;
        int shown,connects,closes,buttonConnects;
        boolean connectAll;
        String closedAddress;
        Object record;
        Helper(Ctx c){mFastConnectService=new WeakReference<>(c);c.helper=this;}
        public void createDevRecord(BluetoothDevice device){}
        public void showFastConnectDialog(int state,BluetoothDevice device){shown++;mIsShowFastConnectDialog=true;}
        public boolean startConnectActivity(BluetoothDevice device,int flags){shown++;mIsShowFastConnectDialog=true;return true;}
        public boolean isA2dpAlreadyConnected(BluetoothDevice device){return false;}
        public void startPairAndConnectLocal(String address){buttonConnects++;connects++;}
        public void connect(boolean allProfiles){connectAll=allProfiles;connects++;}
        public void closeDialogCallBackForAirPods(String address){closes++;closedAddress=address;}
        public Object getDevRecord(BluetoothDevice device){return record;}
        public int getWearType(String address){return 2;}
    }
    static Method method(String name,Class<?>...types)throws Exception{Method m=Class.forName(TYPE).getDeclaredMethod(name,types);m.setAccessible(true);return m;}
    static Method prefix(String name)throws Exception{
        // Kotlin emits private onClientReady$lambda$... helpers too; reflection order is unspecified.
        Method m=Arrays.stream(Class.forName(TYPE).getDeclaredMethods())
            .filter(x->x.getName().equals(name)||x.getName().startsWith(name+"$"))
            .filter(x->!Modifier.isStatic(x.getModifiers()))
            .filter(x->Arrays.equals(x.getParameterTypes(),new Class<?>[]{Object.class}))
            .findFirst().orElseThrow();
        m.setAccessible(true);return m;
    }
    static void drive(){int n=0;while(!Handler.posted.isEmpty()){if(n++>30)throw new AssertionError("loop");Handler.posted.remove(0).run();}}
    static void advert(Helper h,boolean open,String rpa)throws Exception{
        byte[] data=new byte[27];data[0]=7;data[1]=0x19;data[2]=1;data[3]=0x24;data[4]=0x20;data[8]=(byte)(open?0:8);
        scan.invoke(trigger,h,new ScanResult(new BluetoothDevice(rpa),new ScanRecord(data)));
    }
    static Helper fresh(Ctx c)throws Exception{
        return fresh(c,true);
    }
    static Helper fresh(Ctx c,boolean ready)throws Exception{
        Handler.posted.clear();SystemClock.now+=100000;
        Method cancel=method("cancelOpening");cancel.invoke(trigger);
        Field tracker=Class.forName(TYPE).getDeclaredField("tracker");tracker.setAccessible(true);
        tracker.set(null,Class.forName("me.hyperpods.bridge.protocol.LidOpeningTracker").getConstructor().newInstance());
        if(ready)LidSettingsFixture.warm(c);else LidSettingsFixture.reset();
        Helper h=new Helper(c);XposedHelpers.setAdditionalInstanceField(h,"hyperpods.fastConnectTarget",new BluetoothDevice(ADDRESS));return h;
    }
    static Helper admitted(Ctx context)throws Exception{
        Helper helper=fresh(context);
        SupportFixture.publish(context,ADDRESS);
        return helper;
    }
    static void clearIdentity()throws Exception{
        for(String name:new String[]{"identity","identityTarget"}){Field f=Class.forName(TYPE).getDeclaredField(name);f.setAccessible(true);f.set(null,null);}
    }
    public static void main(String[] args)throws Exception{
        trigger=Class.forName(TYPE).getField("INSTANCE").get(null);scan=method("onScanResult",Object.class,ScanResult.class);
        unlock=prefix("onScreenAvailable");client=prefix("onClientReady");destroy=prefix("onHostDestroyed");
        byte[] key=java.util.HexFormat.of().parseHex("9b7d390aa610103405adc857a33402ec");
        SystemClock.now=120000;
        SupportFixture.publish(new Ctx(),ADDRESS);
        method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        // Reuse the registered production presentation hooks, not a fixture copy of the policy.
        Class<?> repair=Class.forName("me.hyperpods.bridge.xposed.NativeFastConnectRepair");
        repair.getMethod("install",Class.class).invoke(repair.getField("INSTANCE").get(null),FastConnectIslandRegression.Helper.class);
        for(String name:new String[]{"showFastConnectDialog","startConnectActivity"}){
            Class<?>[] argsType=name.equals("showFastConnectDialog")?new Class<?>[]{int.class,BluetoothDevice.class}:new Class<?>[]{BluetoothDevice.class,int.class};
            XposedBridge.hooks.put(Helper.class.getDeclaredMethod(name,argsType),XposedBridge.hooks.get(FastConnectIslandRegression.Helper.class.getDeclaredMethod(name,argsType)));
        }
        Ctx playing=new Ctx();playing.services.audio.active=true;Helper playingSheet=admitted(playing);
        advert(playingSheet,true,RPA);drive();advert(playingSheet,true,RPA);drive();
        check("verified scan shows once during media without connecting",playingSheet.shown==1&&playingSheet.connects==0);
        playingSheet.mClientCallBackForAirPods=new Object();client.invoke(trigger,playingSheet);advert(playingSheet,false,RPA);drive();
        check("media sheet still closes on owned closing edge",playingSheet.closes==1&&playingSheet.connects==0);
        Ctx provisional=new Ctx();provisional.services.audio.active=true;Helper rejected=admitted(provisional);clearIdentity();
        advert(rejected,false,RPA);advert(rejected,true,RPA);drive();
        check("unverified close-open cannot bypass media guard",rejected.shown==0&&rejected.connects==0);
        method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        Ctx earlyContext=new Ctx();Helper early=admitted(earlyContext);advert(early,true,RPA);drive();
        check("connect starts before the popup client is registered",early.mClientCallBackForAirPods==null&&early.connects==1);
        check("lid connect uses native cached-device action without button scan pause",early.buttonConnects==0&&early.connectAll);
        early.mClientCallBackForAirPods=new Object();client.invoke(trigger,early);drive();check("late popup client cannot issue a second connection",early.connects==1);
        earlyContext.deviceState=1;advert(early,false,RPA);drive();
        check("closing during native connection dismisses without waiting for handshake",early.closes==1&&early.connects==1);
        Ctx c=new Ctx();Helper h=admitted(c);c.services.power.interactive=false;advert(h,true,RPA);advert(h,false,RPA);c.services.power.interactive=true;unlock.invoke(trigger,h);drive();
        check("closed before unlock cannot display",h.shown==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);advert(h,false,RPA);drive();check("close revokes queued host display",h.shown==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();check("idle opening still shows native sheet",h.shown==1);
        h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);advert(h,false,RPA);drive();check("close after display cancels queued connect even with client",h.connects==0);
        c=new Ctx();h=admitted(c);c.services.power.interactive=false;advert(h,true,RPA);advert(h,false,"70:81:94:0D:FB:AB");c.services.power.interactive=true;unlock.invoke(trigger,h);drive();check("unverified neighbour does not cancel verified opening",h.shown==1);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);destroy.invoke(trigger,h);drive();check("host destroy revokes queued display",h.shown==0);
        c=new Ctx();h=admitted(c);c.services.power.interactive=false;advert(h,true,RPA);XposedHelpers.setAdditionalInstanceField(h,"hyperpods.fastConnectTarget",new BluetoothDevice("AA:BB:CC:DD:EE:FF"));c.services.power.interactive=true;unlock.invoke(trigger,h);drive();check("deferred opening cannot migrate to new target",h.shown==0);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();int connected=h.connects;
        advert(h,false,RPA);drive();advert(h,false,RPA);drive();
        check("displayed close dismisses same address exactly once without reconnect",h.closes==1&&ADDRESS.equals(h.closedAddress)&&h.connects==connected);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);drive();advert(h,false,RPA);drive();check("close waits for native client",h.closes==0);
        int beforeClient=h.connects;h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("late client dismisses closed sheet without a second connect",h.closes==1&&beforeClient==1&&h.connects==beforeClient);
        c=new Ctx();h=admitted(c);h.mIsShowFastConnectDialog=true;h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,RPA);drive();check("preexisting manual sheet is not owned",h.closes==0&&h.shown==0);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,"70:81:94:0D:FB:AB");drive();check("unverified neighbour cannot dismiss verified sheet",h.closes==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);drive();advert(h,false,RPA);destroy.invoke(trigger,h);h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("destroy revokes pending close even after event cancelled",h.closes==0);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,RPA);h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("replacement client does not inherit pending dismissal",h.closes==0);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,RPA);XposedHelpers.setAdditionalInstanceField(h,"hyperpods.fastConnectTarget",new BluetoothDevice("AA:BB:CC:DD:EE:FF"));drive();check("pending close is target bound",h.closes==0);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,RPA);SystemClock.now+=300;advert(h,true,RPA);drive();check("quick reopen revokes queued old dismissal",h.closes==0);advert(h,false,RPA);drive();check("reused sheet remains owned by newest opening",h.closes==1);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,false,"70:81:94:0D:FB:AB");advert(h,true,"70:81:94:0D:FB:AB");drive();advert(h,false,"70:81:94:0D:FB:AC");drive();check("provisional neighbour cannot dismiss sheet",h.closes==0&&h.shown==1);advert(h,false,"70:81:94:0D:FB:AB");drive();check("same provisional source can dismiss own sheet",h.closes==1);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);drive();advert(h,false,RPA);drive();beforeClient=h.connects;SystemClock.now+=16000;h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("expired unregistered sheet cannot dismiss or reconnect later manual client",h.closes==0&&h.connects==beforeClient);
        c=new Ctx();h=admitted(c);h.mClientCallBackForAirPods=new Object();advert(h,true,RPA);drive();advert(h,false,RPA);drive();h.mIsShowFastConnectDialog=false;h.mClientCallBackForAirPods=null;SystemClock.now+=300;advert(h,true,RPA);drive();check("closed sheet can reopen inside old six second cooldown",h.shown==2);
        Field passive=Class.forName("me.hyperpods.bridge.xposed.BluetoothA2dpBridge").getDeclaredField("passiveControlAtMs");passive.setAccessible(true);
        c=new Ctx();h=admitted(c);passive.setLong(null,SystemClock.now-1);advert(h,true,RPA);drive();h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("idle passive multipoint opening actually requests connection",h.shown==1&&h.connects==1);passive.setLong(null,0);
        Field peer=Class.forName("me.hyperpods.bridge.xposed.BluetoothA2dpBridge").getDeclaredField("peerHoldsAudioAtMs");peer.setAccessible(true);
        c=new Ctx();h=admitted(c);peer.setLong(null,SystemClock.now-1);advert(h,true,RPA);drive();h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("actual peer audio still prevents automatic connect",h.shown==1&&h.connects==0);peer.setLong(null,0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();c.services.audio.active=true;h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("playback started before queued connect still vetoes it",h.connects==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();c.services.audio.mode=android.media.AudioManager.MODE_IN_CALL;drive();check("call started before queued connect still vetoes it",h.connects==0);
        c=new Ctx();h=admitted(c);peer.setLong(null,SystemClock.now-600001);advert(h,true,RPA);drive();h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("expired reported peer does not prevent new opening connect",h.connects==1);peer.setLong(null,0);
        c=new Ctx();h=admitted(c);c.deviceState=1;advert(h,true,RPA);drive();h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();check("already connecting native device is not restarted",h.connects==0&&h.buttonConnects==0);
        c=new Ctx();h=admitted(c);c.cachedAvailable=false;advert(h,true,RPA);drive();check("missing native cached device never falls back to pausing lid scans",h.connects==0&&h.buttonConnects==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();XposedHelpers.setAdditionalInstanceField(h,"hyperpods.fastConnectTarget",new BluetoothDevice("AA:BB:CC:DD:EE:FF"));drive();check("target change cancels queued early connection",h.connects==0);
        c=new Ctx();h=admitted(c);clearIdentity();advert(h,false,RPA);advert(h,true,RPA);drive();h.mClientCallBackForAirPods=new Object();client.invoke(trigger,h);drive();method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);advert(h,false,RPA);drive();check("first paired key arriving after connect preserves lid-close ownership",h.shown==1&&h.closes==1);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();SupportFixture.publish(c,"AA:BB:CC:DD:EE:FF");method("adoptIdentity",String.class,byte[].class).invoke(trigger,"AA:BB:CC:DD:EE:FF",key);drive();check("different paired target identity still cancels queued connect",h.connects==0);
        method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);Handler.posted.remove(0).run();byte[] changedKey=key.clone();changedKey[0]^=1;method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,changedKey);drive();check("replacement paired key still revokes queued connect",h.connects==0);
        method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        c=new Ctx();h=fresh(c);clearIdentity();
        me.hyperpods.bridge.protocol.DeviceSupportChannel.INSTANCE.invalidate(c,ADDRESS);
        method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        advert(h,false,RPA);advert(h,true,RPA);drive();
        check("cached name and preliminary identity cannot authorize an unconfirmed target",h.shown==0&&h.connects==0);
        c=new Ctx();h=admitted(c);method("adoptIdentity",String.class,byte[].class).invoke(trigger,ADDRESS,key);
        advert(h,true,RPA);SystemClock.now+=30000;drive();
        check("lease expiry revokes queued opening and connection",h.shown==0&&h.connects==0);
        c=new Ctx();h=admitted(c);advert(h,true,RPA);SupportFixture.publish(c,ADDRESS);drive();
        check("same-address new session cannot inherit queued opening",h.shown==0&&h.connects==0);
        System.out.println("LID_INTENT checks="+checks+" failures=0");
    }
}
