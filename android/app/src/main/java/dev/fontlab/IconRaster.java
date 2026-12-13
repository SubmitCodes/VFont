package dev.fontlab;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.BitmapDrawable;
import org.json.JSONObject;

/** Extend filled icon tiles beneath the launcher's mask without inventing a backing color. */
final class IconRaster {
  private static final java.util.Map<String,int[]> EDGE_CACHE=new java.util.concurrent.ConcurrentHashMap<>();
  private static Object field(Object object,String name)throws Exception {
    var field=object.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(object);
  }
  static boolean nativeTileBacking(Context context,String launcherPkg,JSONObject settings){
    try{
      int desktop=settings.optInt("current_desktop_type");
      boolean desktopOk=desktop==1||(desktop==-1&&"com.android.launcher3".equals(launcherPkg));
      if(!desktopOk||settings.optInt("theme_icons_style_explore")!=1)return false;
      Context application=new ContextWrapper(context){@Override public Context getApplicationContext(){return this;}};
      Class<?> type=Class.forName("com.vivo.content.IconRedrawManger");Object renderer=type.getMethod("getInstance",Context.class).invoke(null,application);
      if(renderer==null||!Integer.valueOf(1).equals(field(renderer,"mDesktopType"))||!Integer.valueOf(1).equals(field(renderer,"mStyleMode"))||!Boolean.FALSE.equals(field(renderer,"mVivoStyleTheme")))return false;
      var open=type.getDeclaredMethod("isOpenTheme");open.setAccessible(true);if(!Boolean.FALSE.equals(open.invoke(renderer)))return false;
      Object[] templates=(Object[])field(renderer,"mIconTemplates");return roundedMask((Bitmap)field(templates[0],"mMaskBitmap"));
    }catch(Exception|LinkageError unavailable){return false;}
  }
  private static Bitmap probeSource(){
    Bitmap source=Bitmap.createBitmap(256,256,Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(source);Paint paint=new Paint();paint.setColor(0xff00c8c8);canvas.drawRect(48,48,208,208,paint);
    paint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));canvas.drawRect(96,96,160,160,paint);
    registerCorners(source,2);
    return source;
  }
  static boolean nativeCornerAdjustment(Context context,String launcherPkg,JSONObject settings,JSONObject evidence){
    Bitmap source=null,rendered=null;
    try{
      int desktop=settings.optInt("current_desktop_type");
      boolean desktopOk=desktop==1||(desktop==-1&&"com.android.launcher3".equals(launcherPkg));
      if(!desktopOk||settings.optInt("theme_icons_style_explore")!=1)return false;
      Context application=new ContextWrapper(context){@Override public Context getApplicationContext(){return this;}};
      Class<?> type=Class.forName("com.vivo.content.IconRedrawManger");Object renderer=type.getMethod("getInstance",Context.class).invoke(null,application);
      var open=type.getDeclaredMethod("isOpenTheme");open.setAccessible(true);
      for(String name:new String[]{"mDesktopType","mStyleMode","mVivoStyleTheme","mStandardShape"})evidence.put(name,String.valueOf(field(renderer,name)));
      evidence.put("open_theme",open.invoke(renderer));
      if(!Integer.valueOf(1).equals(field(renderer,"mDesktopType"))||!Integer.valueOf(1).equals(field(renderer,"mStyleMode"))||!Boolean.FALSE.equals(open.invoke(renderer)))return false;
      boolean launcher=false;Object[] templates=(Object[])field(renderer,"mIconTemplates");Bitmap mask=(Bitmap)field(templates[0],"mMaskBitmap");
      int radius=-1;
      if(!roundedMask(mask)){
        var pm=application.getPackageManager();
        boolean trusted="com.bbk.launcher2".equals(launcherPkg)&&IconCompatibility.isSystem(pm.getApplicationInfo(launcherPkg,0));
        if(!trusted&&"com.android.launcher3".equals(launcherPkg)){
          var info=pm.getActivityInfo(new android.content.ComponentName(launcherPkg,IconCompatibility.HOME),0);
          trusted=IconCompatibility.isSystem(info.applicationInfo);
        }
        if(!trusted)return false;
        radius=(Integer)field(renderer,"mVariableIconRadius");
        Context home=application.createPackageContext(launcherPkg,Context.CONTEXT_INCLUDE_CODE|Context.CONTEXT_IGNORE_SECURITY);
        type=Class.forName("com.example.iconredrawmanager.IconRedrawManager",true,home.getClassLoader());
        renderer=type.getConstructor(Context.class,String.class,int.class,int.class,boolean.class).newInstance(home,IconThemeTask.active()+"/",radius,1,false);launcher=true;
        evidence.put("renderer","launcher").put("mVivoStyleTheme",String.valueOf(field(renderer,"mVivoStyleTheme"))).put("mStandardShape",String.valueOf(field(renderer,"mStandardShape")));
        open=type.getDeclaredMethod("isOpenTheme");open.setAccessible(true);if(!Boolean.FALSE.equals(open.invoke(renderer)))return false;
        templates=(Object[])field(renderer,"mIconTemplates");mask=null;
        for(var bitmapField:templates[0].getClass().getDeclaredFields())if(bitmapField.getType()==Bitmap.class){bitmapField.setAccessible(true);Bitmap candidate=(Bitmap)bitmapField.get(templates[0]);if(roundedMask(candidate)){mask=candidate;break;}}
      }
      evidence.put("rounded_mask",roundedMask(mask));if(!roundedMask(mask))return false;
      source=probeSource();
      rendered=renderProbe(application,type,renderer,launcher,source);
      boolean valid=preservesTransparency(rendered);evidence.put("transparent_output",valid);
      if(rendered!=null){int clear=0,black=0,blackAlpha=0;for(int y=0;y<rendered.getHeight();y++)for(int x=0;x<rendered.getWidth();x++){int pixel=rendered.getPixel(x,y);if((pixel>>>24)==0)clear++;else if((pixel&0xffffff)==0){black++;blackAlpha=Math.max(blackAlpha,pixel>>>24);}}evidence.put("clear",clear).put("black",black).put("black_max_alpha",blackAlpha).put("pixels",rendered.getWidth()*rendered.getHeight()).put("center",Integer.toHexString(rendered.getPixel(rendered.getWidth()/2,rendered.getHeight()/2)));}
      if(valid&&"com.android.launcher3".equals(launcherPkg))calibrateAnimationEdge(application,type,renderer,launcher,launcherPkg,radius,mask,rendered,evidence);
      return valid;
    }catch(Exception|LinkageError unavailable){try{Throwable cause=unavailable;while(cause instanceof java.lang.reflect.InvocationTargetException&&cause.getCause()!=null)cause=cause.getCause();evidence.put("error",cause.getClass().getSimpleName()).put("reason",String.valueOf(cause.getMessage())).put("theme_path",IconThemeTask.active());}catch(Exception ignored){}return false;}
    finally{if(rendered!=null&&rendered!=source)rendered.recycle();if(source!=null)source.recycle();}
  }
  private static Bitmap renderProbe(Context application,Class<?> type,Object renderer,boolean launcher,Bitmap source)throws Exception {
    Drawable drawable=new BitmapDrawable(application.getResources(),source);
    if(Boolean.TRUE.equals(field(renderer,"mVivoStyleTheme"))){
      if(launcher){var method=type.getDeclaredMethod("createVivoStyleThemeIcon",Drawable.class,String.class,String.class,boolean.class,boolean.class,boolean.class);method.setAccessible(true);return (Bitmap)method.invoke(renderer,drawable,"dev.fontlab.rastercheck","",true,false,true);}
      var method=type.getDeclaredMethod("createVivoStyleThemeIcon",Drawable.class,String.class,String.class,boolean.class,int.class,boolean.class);method.setAccessible(true);return (Bitmap)method.invoke(renderer,drawable,"dev.fontlab.rastercheck","",true,17,true);
    }
    var method=type.getDeclaredMethod("createThirdThemeIcon",Drawable.class,boolean.class);method.setAccessible(true);return (Bitmap)method.invoke(renderer,drawable,true);
  }
  private static void calibrateAnimationEdge(Context application,Class<?> type,Object renderer,boolean launcher,String launcherPkg,int radius,Bitmap mask,Bitmap baseline,JSONObject evidence){
    try{
      int mw=mask.getWidth(),mh=mask.getHeight(),left=mw,right=-1,top=mh,bottom=-1;
      for(int y=0;y<mh;y++)for(int x=0;x<mw;x++)if((mask.getPixel(x,y)>>>24)>=248){left=Math.min(left,x);right=Math.max(right,x);top=Math.min(top,y);bottom=Math.max(bottom,y);}
      String bounds=left+","+top+","+right+","+bottom+"/"+mw+"x"+mh;
      evidence.put("mask_bounds",bounds);
      if(baseline==null||baseline.getWidth()!=mw||baseline.getHeight()!=mh)return;
      String cacheKey=(launcher?"L:":"S:")+launcherPkg+":"+field(renderer,"mVivoStyleTheme")+":"+bounds+":"+radius;
      int[] cached=EDGE_CACHE.get(cacheKey);
      if(cached!=null){
        evidence.put("edge_inset",cached[0]);
        if(cached[0]>=0)evidence.put("edge_thickness",cached[1]);
        return;
      }
      int xm=mw/2,ym=mh/2;
      int baseT2=baseline.getPixel(xm,top+2)>>>24,baseB2=baseline.getPixel(xm,bottom-2)>>>24;
      int baseL2=baseline.getPixel(left+2,ym)>>>24,baseR2=baseline.getPixel(right-2,ym)>>>24;
      for(int thickness=1;thickness<=2;thickness++){
        for(int inset=0;inset<=10;inset++){
          Bitmap probe=probeSource(),out=null;
          try{
            registerAnimationEdges(probe,inset,thickness);
            out=renderProbe(application,type,renderer,launcher,probe);
            if(out==null||out.getWidth()!=mw||out.getHeight()!=mh||(out.getPixel(xm,ym)>>>24)!=0)continue;
            int t0=out.getPixel(xm,top)>>>24,t2=out.getPixel(xm,top+2)>>>24;
            int b0=out.getPixel(xm,bottom)>>>24,b2=out.getPixel(xm,bottom-2)>>>24;
            int l0=out.getPixel(left,ym)>>>24,l2=out.getPixel(left+2,ym)>>>24;
            int r0=out.getPixel(right,ym)>>>24,r2=out.getPixel(right-2,ym)>>>24;
            if(t0>=250&&b0>=250&&l0>=250&&r0>=250&&t2<=baseT2+16&&b2<=baseB2+16&&l2<=baseL2+16&&r2<=baseR2+16){
              EDGE_CACHE.put(cacheKey,new int[]{inset,thickness});
              evidence.put("edge_inset",inset).put("edge_thickness",thickness);
              return;
            }
          }finally{if(out!=null&&out!=probe)out.recycle();probe.recycle();}
        }
      }
      EDGE_CACHE.put(cacheKey,new int[]{-1,0});
      evidence.put("edge_inset",-1);
    }catch(Exception ignored){}
  }
  static boolean hasTransparentEdges(Bitmap image,int inset){
    int w=image.getWidth(),h=image.getHeight(),xm=w/2,ym=h/2;
    if(inset<0||inset>=Math.min(w,h)/4)return false;
    return (image.getPixel(xm,inset)>>>24)<=210||(image.getPixel(xm,h-1-inset)>>>24)<=210
        ||(image.getPixel(inset,ym)>>>24)<=210||(image.getPixel(w-1-inset,ym)>>>24)<=210;
  }
  private static int edgeAnchorColor(Bitmap image){
    int w=image.getWidth(),h=image.getHeight();long sum=0,count=0;
    for(int y=12;y<h-12;y+=4)for(int x=12;x<w-12;x+=4){
      int p=image.getPixel(x,y);
      if((p>>>24)>=128){sum+=((p>>16)&255)*299L+((p>>8)&255)*587L+(p&255)*114L;count++;}
    }
    return count>0&&sum/count<128_000L?0xffffffff:0xff000000;
  }
  static void registerAnimationEdges(Bitmap image,int inset,int thickness){
    int w=image.getWidth(),h=image.getHeight(),xm=w/2,ym=h/2,span=1;
    if(inset<0||thickness<1||inset+thickness>=Math.min(w,h)/4)return;
    int color=edgeAnchorColor(image);
    for(int d=-span;d<=span;d++){
      for(int t=0;t<thickness;t++){
        int x=xm+d,y=ym+d;
        if((image.getPixel(x,inset+t)>>>24)<=210)image.setPixel(x,inset+t,color);
        if((image.getPixel(x,h-1-inset-t)>>>24)<=210)image.setPixel(x,h-1-inset-t,color);
        if((image.getPixel(inset+t,y)>>>24)<=210)image.setPixel(inset+t,y,color);
        if((image.getPixel(w-1-inset-t,y)>>>24)<=210)image.setPixel(w-1-inset-t,y,color);
      }
    }
  }
  static void registerCorners(Bitmap image){
    registerCorners(image,4);
  }
  static void registerCorners(Bitmap image,int size){
    if(size!=2&&size!=4)throw new IllegalArgumentException("Invalid calibrated corner size");
    for(int x:new int[]{0,image.getWidth()-size})for(int y:new int[]{0,image.getHeight()-size})for(int dx=0;dx<size;dx++)for(int dy=0;dy<size;dy++)image.setPixel(x+dx,y+dy,0xff000000);
  }
  static boolean preservesTransparency(Bitmap image){
    if(image==null||image.getWidth()<32||image.getHeight()<32||image.getWidth()>1024||image.getHeight()>1024||(image.getPixel(image.getWidth()/2,image.getHeight()/2)>>>24)!=0)return false;
    int clear=0,color=0,total=image.getWidth()*image.getHeight();
    for(int y=0;y<image.getHeight();y++)for(int x=0;x<image.getWidth();x++){
      int pixel=image.getPixel(x,y),alpha=pixel>>>24;if(alpha==0)clear++;
      else {if((pixel&0xffffff)==0&&alpha>8)return false;if((pixel&0xffffff)!=0xffffff)color++;}
    }
    return clear>total*.4&&color>total*.05;
  }
  static boolean roundedMask(Bitmap mask){
    if(mask==null||mask.getWidth()>1024||mask.getHeight()>1024)return false;
    int left=mask.getWidth(),right=-1,top=mask.getHeight(),bottom=-1;
    for(int y=0;y<mask.getHeight();y++)for(int x=0;x<mask.getWidth();x++)if((mask.getPixel(x,y)>>>24)>=248){left=Math.min(left,x);right=Math.max(right,x);top=Math.min(top,y);bottom=Math.max(bottom,y);}
    if(right-left<32||bottom-top<32)return false;
    for(int x:new int[]{left+1,right-1})for(int y:new int[]{top+1,bottom-1})if((mask.getPixel(x,y)>>>24)!=0)return false;
    return true;
  }
  static Bitmap filledTile(Bitmap source){
    return filledTile(source,0.55f);
  }
  static Bitmap filledTile(Bitmap source,float minimumEdge){
    int width=source.getWidth(),height=source.getHeight();if(width>512||height>512||width<16||height<16)return null;
    int[] pixels=new int[width*height];source.getPixels(pixels,0,width,0,0,width,height);
    int left=width,right=-1,top=height,bottom=-1;
    for(int y=0;y<height;y++)for(int x=0;x<width;x++)if((pixels[y*width+x]>>>24)>=248){left=Math.min(left,x);right=Math.max(right,x);top=Math.min(top,y);bottom=Math.max(bottom,y);}
    int w=right-left+1,h=bottom-top+1;
    if(w<width/2||h<height/2||Math.abs(w-h)>Math.max(w,h)/10)return null;
    int[] output=new int[w*h];boolean changed=left!=0||top!=0||w!=width||h!=height;
    for(int y=0;y<h;y++){
      int first=left,last=right,row=(top+y)*width;
      while(first<=last&&(pixels[row+first]>>>24)<248)first++;
      while(last>=first&&(pixels[row+last]>>>24)<248)last--;
      // A filled rounded tile has broad top/bottom edges and no transparent holes.
      if(last-first+1<w*minimumEdge)return null;
      for(int x=first;x<=last;x++)if((pixels[row+x]>>>24)<248)return null;
      for(int x=0;x<w;x++){
        int from=Math.max(first,Math.min(last,left+x));output[y*w+x]=pixels[row+from]|0xff000000;
        changed|=from!=left+x||(pixels[row+from]>>>24)!=255;
      }
    }
    return changed?Bitmap.createBitmap(output,w,h,Bitmap.Config.ARGB_8888):null;
  }
}
