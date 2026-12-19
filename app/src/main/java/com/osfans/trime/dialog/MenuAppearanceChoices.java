package com.osfans.trime.dialog;

import com.osfans.trime.Config;
import com.osfans.trime.KeyboardState;
import com.osfans.trime.editor.LuaPatchManager;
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
     * ★★ 2026-12-19：名称两级缓存（进程内 Map + SharedPreferences），解决 Q40 换色菜单卡顿。
     *
     * <p>上游每打开一次配色菜单都会对每个样式执行一遍 main.lua 只为取一个 name。
     * Q40 的样式脚本 1300+ 行、20 多个样式 ⇒ 串行跑 20 多次 lua，明显卡。
     * 本地老版本 StyleDialog 早有此缓存（见 2026-10-25 注释），合并时丢了，
     * 这里补回。缓存 key 带上文件修改时间，编辑了 lua 会自动失效。
     */
    private static final java.util.Map<String,String> sNameCache=new java.util.HashMap<>();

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
        try{globals.loadfilex(source.getAbsolutePath(),env).call();LuaPatchManager.applyFile(globals,env,source);}catch(Exception ignored){/* A broken optional name must not hide an installed choice. */}
        LuaValue name=env.get("name");String label=name.type()==LuaValue.TSTRING?name.tojstring().trim():"";
        String result=label.isEmpty()?fallback:label;
        sNameCache.put(cacheKey,result);
        try{
            com.osfans.trime.util.Function.saveString(
                    com.androlua.LuaApplication.getInstance(),prefKey,result);
        }catch(Throwable ignore){}
        return result;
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
