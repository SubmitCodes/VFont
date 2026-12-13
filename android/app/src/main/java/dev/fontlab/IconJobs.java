package dev.fontlab;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/** Shell-side bridge: fixed task, validated identifiers, no caller-supplied commands. */
final class IconJobs {
  static final String FINGERPRINT="vivo/PD2454/PD2454:17/CP2A.260605.016_V000L1/261030013318:user/release-keys";
  static final String PACKAGE="com.vivo.upslide";
  static final String APK_HASH="413c6c9d96e756ddd715ce16a77734e956fe34790b3e13b6387f919698228e66";
  // Reference identities label the physically tested profile; they do not block other firmware.
  private static volatile Boolean obbRequired;

  static JSONObject check(Context context) throws Exception { return NativeTransport.inspect(context).profile; }

  private static File canonicalDir(String path) throws Exception {
    File dir=new File(path);
    if(!dir.isDirectory() || Files.isSymbolicLink(dir.toPath()) || !dir.getCanonicalPath().equals(path)) return null;
    return dir;
  }

  private static void deleteTree(File folder) throws Exception {
    if(folder==null || !folder.exists()) return;
    if(Files.isSymbolicLink(folder.toPath()) || !folder.isDirectory()) throw new IllegalStateException("Unexpected job directory");
    File[] children=folder.listFiles();
    if(children!=null)for(File child:children) {
      if(Files.isSymbolicLink(child.toPath()) || !child.isFile()) throw new IllegalStateException("Unexpected job entry");
      child.delete();
    }
    folder.delete();
  }

  private static File obbIconsDir(boolean create) throws Exception {
    File obbRoot=canonicalDir(IconSystemTask.OBB_ROOT);
    if(obbRoot==null) return null;
    File obbIcons=new File(obbRoot,"icons");
    if(create && !obbIcons.exists()) obbIcons.mkdir();
    if(!obbIcons.isDirectory() || Files.isSymbolicLink(obbIcons.toPath())
        || !obbIcons.getCanonicalPath().equals(IconSystemTask.OBB_JOBS)) return null;
    return obbIcons;
  }

  private static byte[] readBoundedFile(File file,int limit) throws Exception {
    if(Files.isSymbolicLink(file.toPath()) || !file.isFile() || file.length()>limit)
      throw new IllegalStateException("Invalid icon receipt");
    try(java.io.InputStream in=Files.newInputStream(file.toPath(),LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes=FullThemeStore.readBounded(in,limit+1);
      if(bytes.length>limit) throw new IllegalStateException("Invalid icon receipt");
      return bytes;
    }
  }

  private static void cleanExpiredObbJobs(File obbIcons) {
    File[] entries=obbIcons.listFiles();
    if(entries==null) return;
    long now=System.currentTimeMillis();
    long completedCutoff=now-60_000L;
    long incompleteCutoff=now-10L*60*1000;
    for(File entry:entries) {
      try {
        if(Files.isSymbolicLink(entry.toPath())) continue;
        String name=entry.getName();
        long modified=entry.lastModified();
        if(name.startsWith("job-") && entry.isDirectory()) {
          if((new File(entry,"result.json").isFile() && modified<completedCutoff) || modified<incompleteCutoff)
            deleteTree(entry);
        } else if(name.startsWith("fallback-") && entry.isFile() && modified<incompleteCutoff) {
          entry.delete();
        }
      } catch(Exception ignored) {}
    }
  }

  private static void stageCopy(File sourceDir,File targetDir) throws Exception {
    if(!targetDir.mkdirs()) throw new IllegalStateException("Could not prepare fallback icon job");
    File[] files=sourceDir.listFiles();
    if(files==null) throw new IllegalStateException("Icon job files are unavailable");
    for(File source:files) {
      if(Files.isSymbolicLink(source.toPath()) || !source.isFile()) throw new IllegalStateException("Unexpected icon job file");
      File dest=new File(targetDir,source.getName());
      try(java.io.InputStream in=Files.newInputStream(source.toPath(),LinkOption.NOFOLLOW_LINKS);
          FileChannel ch=FileChannel.open(dest.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
          java.io.OutputStream out=Channels.newOutputStream(ch)) {
        FullThemeStore.copyStream(in,out);
        ch.force(true);
      }
    }
  }

  /** Called only by the Rust font policy through the private service JNI helper. */
  static void font(Context context,String tx,String script) throws Exception {
    if(!IconSystemTask.token(tx,32) || script==null || script.length()>3400)
      throw new IllegalArgumentException("Invalid font transaction");
    File dataRoot=canonicalDir(IconSystemTask.DATA_ROOT), obbRoot=canonicalDir(IconSystemTask.OBB_ROOT);
    if(dataRoot==null && obbRoot==null)
      throw new IllegalStateException("Font receipt directory is unavailable");
    File dataReceipt=dataRoot==null?null:new File(dataRoot,"font-"+tx+".result");
    File obbReceipt=obbRoot==null?null:new File(obbRoot,"font-"+tx+".result");
    for(File root:new File[]{dataRoot,obbRoot}) {
      if(root==null)continue;
      for(String suffix:new String[]{".result",".probe"}) {
        File existing=new File(root,"font-"+tx+suffix);
        if(existing.exists() || Files.isSymbolicLink(existing.toPath()))
          throw new IllegalStateException("Font transaction already exists");
      }
    }
    String nonce=UUID.randomUUID().toString().replace("-","");
    StringBuilder probeDirs=new StringBuilder();
    if(dataRoot!=null)probeDirs.append(" '").append(dataRoot.getPath()).append('\'');
    if(obbRoot!=null)probeDirs.append(" '").append(obbRoot.getPath()).append('\'');
    String wrapped="uid=$(id -u); [ \"$uid\" = 1000 ] || exit 1; rec=''; "
        +"for d in"+probeDirs+"; do "
        +"p=\"$d/font-"+tx+".probe\"; "
        +"if (set -C; : > \"$p\") 2>/dev/null; then rm -f \"$p\" && rec=\"$d/font-"+tx+".result\" && break; fi; "
        +"done; [ -n \"$rec\" ] || exit 1; "
        +"("+script+"); r=$?; "
        +"(set -C; printf '%s|%s|%s|%s\\n' "+tx+" \"$uid\" "+nonce+" \"$r\" > \"$rec\")";
    String command="[ $(id -u) = 1000 ] && /system/bin/timeout 45 /system/bin/sh -c '"
        +wrapped.replace("'","'\\''")+"' </dev/null >/dev/null 2>&1 &";
    dispatch(NativeTransport.inspect(context),new File("font-"+tx),command);
    long deadline=SystemClock.uptimeMillis()+50_000;
    while(SystemClock.uptimeMillis()<deadline) {
      File receipt=dataReceipt!=null&&dataReceipt.isFile()?dataReceipt:(obbReceipt!=null&&obbReceipt.isFile()?obbReceipt:null);
      if(receipt!=null) {
        String text=new String(readBoundedFile(receipt,160),java.nio.charset.StandardCharsets.US_ASCII);
        if(text.endsWith("\n")) {
          if(!text.matches(tx+"\\|1000\\|"+nonce+"\\|[0-9]{1,3}\\n"))
            throw new IllegalStateException("Font receipt mismatch");
          Files.delete(receipt.toPath());
          obbRequired=receipt==obbReceipt;
          if(!text.equals(tx+"|1000|"+nonce+"|0\n"))
            throw new IllegalStateException("Native font transaction was rejected. Check the current font; Restore is available");
          return;
        }
      }
      Thread.sleep(100);
    }
    throw new IllegalStateException("Native font transaction timed out. Check the current font before retrying; Restore is available");
  }

  private static int query(NativeTransport transport,boolean feature) throws Exception {
    Parcel data=Parcel.obtain(),reply=Parcel.obtain();
    try {
      data.writeInterfaceToken(NativeTransport.DESCRIPTOR);
      if(feature)data.writeInt(3);else data.writeString(PACKAGE);
      if(!transport.binder.transact(feature?transport.protocol.feature:transport.protocol.fd,data,reply,0))throw new IllegalStateException("Native icon protocol unavailable");
      reply.readException();return reply.readInt();
    }finally{data.recycle();reply.recycle();}
  }

  private static final class Observer extends Binder {
    final NativeTransport.Protocol protocol;
    final CountDownLatch ended=new CountDownLatch(1);
    volatile boolean failed;
    Observer(NativeTransport.Protocol protocol){this.protocol=protocol;attachInterface(null,NativeTransport.OBSERVER);}
    @Override protected boolean onTransact(int code,Parcel data,Parcel reply,int flags) throws RemoteException {
      if(code==INTERFACE_TRANSACTION){if(reply!=null)reply.writeString(NativeTransport.OBSERVER);return true;}
      if(code!=protocol.start&&code!=protocol.end&&code!=protocol.progress&&code!=protocol.error)return super.onTransact(code,data,reply,flags);
      data.enforceInterface(NativeTransport.OBSERVER);
      if(Binder.getCallingUid()!=1000 || !PACKAGE.equals(data.readString()) || data.readInt()!=0)
        throw new SecurityException("Unexpected native icon observer");
      if(code==protocol.progress){data.readLong();data.readLong();}
      if(code==protocol.error){data.readInt();failed=true;}
      if(android.os.Build.VERSION.SDK_INT>=33)data.enforceNoDataAvail();
      else if(data.dataAvail()>0)throw new android.os.BadParcelableException("Unexpected observer payload");
      if(code==protocol.end)ended.countDown();
      return true;
    }
  }

  private static void dispatch(NativeTransport transport,File folder,String command) throws Exception {
    dispatch(transport,folder,command,null);
  }

  private static void dispatch(NativeTransport transport,File folder,String command,boolean[] submitted) throws Exception {
    if(query(transport,false)!=-1)throw new IllegalStateException("A native backup is already running; try again when it finishes");
    if(query(transport,true)!=1)throw new IllegalStateException("Native icon transport is unsupported");
    // The system service rejects a descriptor opened through another app's emulated-storage mount.
    File archive=new File("/data/local/tmp","vfont-icons-"+folder.getName()+".zip");
    if(!archive.createNewFile())throw new IllegalStateException("Icon dispatch already exists");
    try {
      // UID1000 has no external-root mapping. An empty ZIP reaches the fixed command without extracting files.
      try(ZipOutputStream zip=new ZipOutputStream(new FileOutputStream(archive))){}
      Observer observer=new Observer(transport.protocol);
      Parcel data=Parcel.obtain(),reply=Parcel.obtain();
      try(ParcelFileDescriptor input=ParcelFileDescriptor.open(archive,ParcelFileDescriptor.MODE_READ_ONLY)) {
        data.writeInterfaceToken(NativeTransport.DESCRIPTOR);data.writeString(PACKAGE);data.writeTypedObject(input,0);
        data.writeBoolean(false);data.writeStringArray(new String[]{command});data.writeStrongBinder(observer);
        data.writeStringList(Collections.emptyList());data.writeStringList(Collections.emptyList());data.writeInt(32768);
        if(submitted!=null)submitted[0]=true;
        if(!transport.binder.transact(transport.protocol.restore,data,reply,0))throw new IllegalStateException("Native icon dispatch unavailable");
        reply.readException();
        if(!reply.readBoolean())throw new IllegalStateException("Native icon dispatch failed; reopen the manager to check recovery");
      }finally{data.recycle();reply.recycle();}
      if(!observer.ended.await(2,TimeUnit.SECONDS) || observer.failed || query(transport,false)!=-1)
        throw new IllegalStateException("Native icon dispatch did not close; reopen the manager to check recovery");
    }finally{archive.delete();}
  }

  private static JSONObject readResult(File result,String tx,String expectedNonce) throws Exception {
    String text=new String(readBoundedFile(result,256*1024),java.nio.charset.StandardCharsets.UTF_8);
    JSONObject parsed=new JSONObject(text);
    if(!tx.equals(parsed.optString("tx"))) throw new IllegalStateException("Icon receipt mismatch");
    if(expectedNonce!=null) {
      if(!expectedNonce.equals(parsed.optString("nonce"))) throw new IllegalStateException("Icon receipt mismatch");
      parsed.remove("nonce");
    }
    return parsed;
  }

  private static String runViaObb(Context context,String apk,String tx,String sha256,File dataFolder) throws Exception {
    File obbIcons=obbIconsDir(true);
    if(obbIcons==null) throw new IllegalStateException("Fallback icon job directory is unavailable");
    cleanExpiredObbJobs(obbIcons);
    File obbFolder=IconSystemTask.obbJob(tx), obbResult=new File(obbFolder,"result.json"),
        obbProgress=new File(obbFolder,"progress.json"), dataProgress=new File(dataFolder,"progress.json"),
        dataResult=new File(dataFolder,"result.json");
    if(obbFolder.exists() || Files.isSymbolicLink(obbFolder.toPath()))
      throw new IllegalStateException("Fallback icon job already exists");
    String nonce=UUID.randomUUID().toString().replace("-","");
    boolean[] submitted={false};
    Exception dispatchError=null;
    try {
      stageCopy(dataFolder,obbFolder);
      File obbRequest=new File(obbFolder,"request.json");
      if(!sha256.equals(IconSystemTask.hash(readBoundedFile(obbRequest,256*1024))) || obbResult.exists() || Files.isSymbolicLink(obbResult.toPath()))
        throw new IllegalStateException("Fallback icon request is invalid");
      String command="[ $(id -u) = 1000 ] && [ ! -e '"+obbResult.getPath()+"' ] && "
          +"CLASSPATH='"+apk+"' /system/bin/timeout 180 /system/bin/app_process /system/bin dev.fontlab.IconSystemTask "
          +tx+" "+sha256+" obb "+nonce+" </dev/null >/dev/null 2>&1 &";
      try {
        dispatch(NativeTransport.inspect(context),new File("obb-"+tx),command,submitted);
      } catch(Exception error) {
        if(!submitted[0]) throw error;
        dispatchError=error;
      }
      String lastProgress="";
      long deadline=SystemClock.uptimeMillis()+190_000;
      while(SystemClock.uptimeMillis()<deadline) {
        if(obbProgress.isFile()) {
          try {
            String p=new String(readBoundedFile(obbProgress,2048),java.nio.charset.StandardCharsets.UTF_8);
            if(!p.equals(lastProgress)) {IconSystemTask.writeJson(dataProgress,new JSONObject(p));lastProgress=p;}
          } catch(Exception ignored) {}
        }
        if(obbResult.isFile()) {
          JSONObject parsed=readResult(obbResult,tx,nonce);
          IconSystemTask.writeJson(dataResult,parsed);
          return parsed.toString();
        }
        Thread.sleep(200);
      }
      if(dispatchError!=null) throw dispatchError;
      throw new IllegalStateException("No icon receipt. Reopen the manager and use Restore if icons changed");
    } finally {
      if(!submitted[0] || obbResult.isFile()) {
        try {deleteTree(obbFolder);} catch(Exception ignored) {}
        obbIcons.delete();
      }
    }
  }

  static String run(Context context,String apk,String tx,String sha256) throws Exception {
    if (!IconSystemTask.token(tx,32) || !IconSystemTask.token(sha256,64)
        || !apk.matches("/data/app/[A-Za-z0-9_~+=/.-]+/base\\.apk"))
      throw new IllegalArgumentException("Invalid icon job");
    File folder=IconSystemTask.job(tx), request=new File(folder,"request.json"), result=new File(folder,"result.json");
    if(Files.isSymbolicLink(folder.toPath()) || !folder.getAbsolutePath().equals(folder.getCanonicalPath())
        || !sha256.equals(IconSystemTask.hash(readBoundedFile(request,256*1024))) || result.exists() || Files.isSymbolicLink(result.toPath()))
      throw new IllegalStateException("Icon request is missing, changed, or already finished");
    if(Boolean.TRUE.equals(obbRequired)) return runViaObb(context,apk,tx,sha256,folder);
    File obbIcons=obbIconsDir(true), fallbackMarker=null;
    String fallbackNonce=null;
    if(obbIcons!=null) {
      fallbackMarker=new File(obbIcons,"fallback-"+tx);
      if(fallbackMarker.exists() || Files.isSymbolicLink(fallbackMarker.toPath()))
        throw new IllegalStateException("Icon fallback marker already exists");
      fallbackNonce=UUID.randomUUID().toString().replace("-","");
    }
    File probe=new File(folder,"probe-"+tx);
    if(probe.exists() || Files.isSymbolicLink(probe.toPath()))
      throw new IllegalStateException("Icon probe already exists");
    String worker="[ ! -e '"+result.getPath()+"' ] && "
        +"CLASSPATH='"+apk+"' /system/bin/timeout 180 /system/bin/app_process /system/bin dev.fontlab.IconSystemTask "
        +tx+" "+sha256;
    String command=fallbackMarker==null
        ?"[ $(id -u) = 1000 ] && "+worker+" </dev/null >/dev/null 2>&1 &"
        :"[ $(id -u) = 1000 ] && { if [ -r '"+request.getPath()+"' ] && (set -C; : > '"+probe.getPath()+"') 2>/dev/null; "
            +"then rm -f '"+probe.getPath()+"' && "+worker+"; "
            +"else (set -C; printf '%s|%s\\n' "+tx+" "+fallbackNonce+" > '"+fallbackMarker.getPath()+"') 2>/dev/null; fi; } </dev/null >/dev/null 2>&1 &";
    // Dispatch only the bounded worker; Vivo's command runner has a shorter lifetime than an icon batch.
    dispatch(NativeTransport.inspect(context),folder,command);
    long deadline=SystemClock.uptimeMillis()+190_000;
    while(SystemClock.uptimeMillis()<deadline) {
      if(result.isFile()) {
        obbRequired=Boolean.FALSE;
        if(obbIcons!=null) obbIcons.delete();
        return readResult(result,tx,null).toString();
      }
      if(fallbackMarker!=null && fallbackMarker.isFile()) {
        String markerText=new String(readBoundedFile(fallbackMarker,96),java.nio.charset.StandardCharsets.US_ASCII);
        if(markerText.equals(tx+"|"+fallbackNonce+"\n")) {
          Files.delete(fallbackMarker.toPath());
          obbRequired=Boolean.TRUE;
          return runViaObb(context,apk,tx,sha256,folder);
        }
      }
      Thread.sleep(200);
    }
    throw new IllegalStateException("No icon receipt. Reopen the manager and use Restore if icons changed");
  }
}
