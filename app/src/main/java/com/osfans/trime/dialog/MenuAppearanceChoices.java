package com.osfans.trime.dialog;

import com.osfans.trime.Config;
import com.osfans.trime.KeyboardState;
import com.osfans.trime.editor.LuaPatchManager;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.jse.JsePlatform;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Appearance choices for the key-area menu, using the existing save/reload path. */
public final class MenuAppearanceChoices {
    public static final class Item {
        public final String id,label;
        public final boolean selected;
        private Item(String id,String label,boolean selected){this.id=id;this.label=label;this.selected=selected;}
    }
    public final boolean themes;
    public final KeyboardState state;
    public final List<Item> items;
    private final String theme;

    public MenuAppearanceChoices(boolean themes){
        this.themes=themes;state=Config.getKeyboardState();theme=Config.getTheme(state);
        String current=themes?theme:Config.getStyle(state);
        boolean inherited=themes?state.fallback()!=null&&!Config.hasThemeOverride(state):!Config.hasStyleOverride(state);
        List<Item> choices=new ArrayList<>();
        for(String id:themes?Config.getThemes():Config.getStyles(state)){
            File source=source(id);
            String label=displayName(themes?id:theme,source,id);
            choices.add(new Item(id,label,!inherited&&id.equals(current)));
        }
        OptionsDialog.LocaleComparator comparator=new OptionsDialog.LocaleComparator();
        choices.sort((a,b)->{int result=comparator.compare(a.label,b.label);return result!=0?result:comparator.compare(a.id,b.id);});
        if(!themes||state.fallback()!=null){
            String label=themes?"继承"+state.fallback().label+"主题":"使用继承或主题默认样式";
            choices.add(0,new Item(null,label,inherited));
        }
        items=Collections.unmodifiableList(choices);
    }
    private File source(String id){
        return themes?new File(Config.getThemeDir(id),"main.lua"):new File(Config.getThemeDir(theme),"styles/"+id+"/main.lua");
    }
    private static String displayName(String theme,File source,String fallback){
        // ★★ 2026-12-19：只显示 lua 里的 name，不追加 " (id)"。
        //   1.0.7 上游在这里加了括号 ID，但我们的主题/配色向来只显示前面的中文名，
        //   合并后用户反馈「名字都带上括号了」——恢复老行为。
        return resourceName(theme,source,fallback);
    }
    /** Effective selection shown by the fixed entry, including inherited values. */
    public static String currentName(boolean themes){
        String theme=Config.getTheme();String id=themes?theme:Config.getStyle();
        File source=themes?new File(Config.getThemeDir(theme),"main.lua"):new File(Config.getThemeDir(theme),"styles/"+id+"/main.lua");
        return resourceName(theme,source,id);
    }
    /** 样式显示名（带缓存）。StyleDialog / 设置页与菜单统一走这里，避免每次打开都跑一遍 lua。 */
    public static String styleName(String theme,String styleId){
        return resourceName(theme,new File(Config.getThemeDir(theme),"styles/"+styleId+"/main.lua"),styleId);
    }
    /** 主题显示名（带缓存）。 */
    public static String themeName(String themeId){
        return resourceName(themeId,new File(Config.getThemeDir(themeId),"main.lua"),themeId);
    }
    /**
     * ★ 2026-12-20：并行解析多个样式的显示名（顺带把 swatch 也缓存了）。
     * 每项 lua 各自独立 Globals/env，可并行；首次进某主题时把 N 次串行 lua 摊到多核上。
     */
    private static final java.util.concurrent.ExecutorService NAME_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(
                    Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1)),
                    runnable -> {
                        Thread t = new Thread(runnable, "style-name");
                        t.setDaemon(true);
                        return t;
                    });

    public static String[] styleNames(String theme,String[] ids){
        if(ids==null)return new String[0];
        String[] out=new String[ids.length];
        if(ids.length<=2){
            for(int i=0;i<ids.length;i++)out[i]=styleName(theme,ids[i]);
            return out;
        }
        java.util.List<java.util.concurrent.Future<?>> futures=new java.util.ArrayList<>(ids.length);
        for(int i=0;i<ids.length;i++){
            final int idx=i;
            futures.add(NAME_POOL.submit(()->{
                try{out[idx]=styleName(theme,ids[idx]);}
                catch(Throwable t){out[idx]=ids[idx];}
            }));
        }
        for(java.util.concurrent.Future<?> f:futures){
            try{f.get();}
            catch(Throwable ignore){if(Thread.currentThread().isInterrupted())Thread.currentThread().interrupt();}
        }
        for(int i=0;i<out.length;i++)if(out[i]==null)out[i]=ids[i];
        return out;
    }
    /**
     * ★★ 2026-12-19：名称两级缓存（进程内 Map + SharedPreferences），解决 Q40 换色菜单卡顿。
     *
     * <p>上游每打开一次配色菜单都会对每个样式执行一遍 main.lua 只为取一个 name。
     * Q40 的样式脚本 1300+ 行、20 多个样式 ⇒ 串行跑 20 多次 lua，明显卡。
     * 本地老版本 StyleDialog 早有此缓存（见 2026-10-25 注释），合并时丢了，
     * 这里补回。缓存 key 带上文件修改时间，编辑了 lua 会自动失效。
     */
    private static final java.util.Map<String,String> sNameCache=new java.util.concurrent.ConcurrentHashMap<>();

    public static String resourceName(String theme,File source,String fallback){
        String cacheKey=source.getAbsolutePath()+"@"+source.lastModified();
        String cached=sNameCache.get(cacheKey);
        if(cached!=null)return cached;
        String prefKey="menu_appearance_name:"+cacheKey;
        try{
            String stored=com.osfans.trime.util.Function.loadString(
                    com.androlua.LuaApplication.getInstance(),prefKey,null);
            if(stored!=null&&!stored.isEmpty()){
                sNameCache.put(cacheKey,stored);
                return stored;
            }
        }catch(Throwable ignore){}
        Globals globals=JsePlatform.standardGlobals();globals.finder=AppearanceDialogSupport.finder(theme);
        LuaTable env=new LuaTable(),meta=new LuaTable();meta.set("__index",globals);env.setmetatable(meta);
        boolean luaOk=false;
        try{globals.loadfilex(source.getAbsolutePath(),env).call();LuaPatchManager.applyFile(globals,env,source);luaOk=true;}catch(Exception ignored){/* A broken optional name must not hide an installed choice. */}
        LuaValue name=env.get("name");String label=name.type()==LuaValue.TSTRING?name.tojstring().trim():"";
        String result=label.isEmpty()?fallback:label;
        // ★ 2026-12-20：解析名称的这一次 lua 顺带把配色的 key 背景/颜色也取出来缓存，
        //   省得「主题与定制」再为每个配色单独跑一遍 main.lua。
        // ★ 2026-12-20 修复：lua 执行失败时只返回 fallback，不写缓存——
        //   否则一次偶发失败会把「id 当名字」永久写进内存+磁盘，改文件前一直显示错名。
        if(luaOk){
            cacheSwatchFromEnv(source,cacheKey,env);
            sNameCache.put(cacheKey,result);
            savePrefReplacingOld("menu_appearance_name:",source.getAbsolutePath(),prefKey,result);
        }
        return result;
    }
    /**
     * ★ 2026-12-20：写新缓存时顺手清掉同一文件旧修改时间留下的条目。
     * 缓存 key 带 mtime，每编辑一次 lua 就会多一个永不过期的旧 key；不清的话首选项会只增不减。
     */
    private static void savePrefReplacingOld(String prefix,String sourcePath,String currentKey,String value){
        try{
            com.osfans.trime.util.Function.saveString(
                    com.androlua.LuaApplication.getInstance(),currentKey,value);
            android.content.SharedPreferences pref=com.osfans.trime.util.Function.getPref(
                    com.androlua.LuaApplication.getInstance());
            String base=prefix+sourcePath+"@";
            for(String k:new java.util.ArrayList<>(pref.getAll().keySet())){
                if(k.startsWith(base)&&!k.equals(currentKey))pref.edit().remove(k).apply();
            }
        }catch(Throwable ignore){}
    }
    /** ★ 2026-12-20：配色 swatch（key 背景路径 + 颜色）缓存，与名称缓存同 key、同一次 lua 产出。 */
    private static final java.util.Map<String,String> sSwatchCache=new java.util.concurrent.ConcurrentHashMap<>();
    private static final String SWATCH_SEP="\u0000";

    /**
     * 读已缓存的配色 swatch：返回 {bgPath, colorIntString}；没有则返回 null（不执行 lua）。
     * 供「主题与定制」页的 KeyboardPreview.styleSwatch 直接复用。
     */
    public static String[] cachedSwatch(String theme,String styleId){
        File source=new File(Config.getThemeDir(theme),"styles/"+styleId+"/main.lua");
        String cacheKey=source.getAbsolutePath()+"@"+source.lastModified();
        String packed=sSwatchCache.get(cacheKey);
        if(packed==null){
            try{
                packed=com.osfans.trime.util.Function.loadString(
                        com.androlua.LuaApplication.getInstance(),"style_swatch:"+cacheKey,null);
            }catch(Throwable ignore){}
            if(packed!=null)sSwatchCache.put(cacheKey,packed);
        }
        if(packed==null)return null;
        int sep=packed.indexOf(SWATCH_SEP);
        if(sep<0)return null;
        String bgPath=packed.substring(0,sep);
        String colorStr=packed.substring(sep+1);
        if(colorStr.isEmpty())return null;
        return new String[]{bgPath,colorStr};
    }

    /** 从已执行完的样式 env 里取 key 键的背景图路径与颜色，写内存 + 磁盘缓存。 */
    private static void cacheSwatchFromEnv(File source,String cacheKey,LuaValue env){
        try{
            String path=source.getPath();
            if(!path.contains("/styles/")&&!path.contains("\\styles\\"))return;
            Style style=new Style(env);
            KeyStyle keyStyle=style.getKeyStyle("key");
            LuaValue bgName=keyStyle.getTable().get("background");
            String bgPath="";
            if(bgName!=null&&bgName.isstring()){
                String p=Config.findImagePath(bgName.tojstring());
                if(p!=null&&!p.isEmpty())bgPath=p;
            }
            int color=keyStyle.getBackgroundColor();
            String packed=bgPath+SWATCH_SEP+color;
            sSwatchCache.put(cacheKey,packed);
            savePrefReplacingOld("style_swatch:",source.getAbsolutePath(),"style_swatch:"+cacheKey,packed);
        }catch(Throwable ignore){}
    }

    /** A detached menu or a removed resource must not change another mode's settings. */
    public boolean apply(Item item){
        if(!items.contains(item)||state!=Config.getKeyboardState()||!theme.equals(Config.getTheme(state)))return false;
        if(item.id!=null&&!source(item.id).isFile())return false;
        if(item.selected)return true;
        AppearanceDialogSupport.apply(themes?AppearanceDialogSupport.Target.THEME:AppearanceDialogSupport.Target.STYLE,state,null,()->{
            if(themes){if(item.id==null)Config.clearTheme(state);else Config.setTheme(item.id,state);}
            else{if(item.id==null)Config.clearStyle(state);else Config.setStyle(item.id,state);}
        },null);
        return true;
    }
}
