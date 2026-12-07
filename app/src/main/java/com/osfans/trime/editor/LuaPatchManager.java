package com.osfans.trime.editor;

import android.util.Log;

import org.luaj.Globals;
import org.luaj.LuaString;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Sidecar patches are executed after the original chunk, in its actual environment.
 *
 *  <p>每个补丁头部记录生成时 base 的 SHA-256（{@link #BASE_HEADER}）。base 内容变化后旧补丁的
 *  指纹不再匹配：{@link #verifyBase} 会抛 {@link BaseChangedException}（严格场景，例如把补丁
 *  固化进源码的合并操作）；而加载/编辑场景走 {@link #applyResolving} / {@link #applyFile}，
 *  会把指纹自动重绑到当前 base 后继续应用。补丁正文是 rawset 绝对覆盖，与 base 具体字段值无关，
 *  因此重绑通常安全；只有补丁引用了已被删除的表时应用才会失败，此时降级为日志、不阻塞加载。 */
public final class LuaPatchManager {
    private static final String TAG = "LuaPatchManager";
    private LuaPatchManager() {}
    public static boolean isPatch(String name) { return name.endsWith(".custom.lua"); }
    public static File file(File base) {
        String name=base.getName();
        if(!name.endsWith(".lua")||isPatch(name)) throw new IllegalArgumentException("Not a base Lua file: "+base);
        return new File(base.getParentFile(),name.substring(0,name.length()-4)+".custom.lua");
    }
    /** 读取 base 对应的补丁文本（base 必须是 .lua 且不是 .custom.lua）。
     *  非法参数统一抛 {@link IOException}，避免调用方只 catch IOException 时漏掉 unchecked 异常。 */
    public static String read(File base) throws IOException {
        String name=base.getName();
        if(!name.endsWith(".lua")||isPatch(name))throw new IOException("不是 base Lua 文件: "+base);
        File patch=file(base); return patch.exists()?readText(patch):"";
    }
    private static String readText(File path) throws IOException {
        try(InputStream in=new FileInputStream(path);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);
            return new String(out.toByteArray(),StandardCharsets.UTF_8);
        }
    }
    private static void writeText(File path,String text) throws IOException {
        File parent=path.getParentFile();
        if(parent!=null&&!parent.exists()&&!parent.mkdirs())throw new IOException("无法创建目录: "+parent);
        try(FileOutputStream out=new FileOutputStream(path)){out.write(text.getBytes(StandardCharsets.UTF_8));out.getFD().sync();}
    }
    public static void apply(Globals globals,LuaTable env,String patch) {
        if(!patch.trim().isEmpty())globals.load(patch,"@editor.custom.lua",env).call(env);
    }
    private static final String BASE_HEADER="-- Trime editor base-sha256: ";

    /** base 内容变化导致补丁指纹不匹配（预期情况，可自动重绑）。 */
    public static final class BaseChangedException extends IllegalArgumentException {
        public BaseChangedException(String message){super(message);}
    }

    private static String fingerprint(String base) {
        try {byte[] bytes=MessageDigest.getInstance("SHA-256").digest(base.getBytes(StandardCharsets.UTF_8));StringBuilder out=new StringBuilder();for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));return out.toString();}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    /** 去掉 UTF-8 BOM，避免指纹头被 BOM 挡住而误判为「无头补丁」从而绕过校验。 */
    private static String stripBom(String s){return !s.isEmpty()&&s.charAt(0)=='\ufeff'?s.substring(1):s;}
    private static int headerEnd(String patch){return patch.indexOf('\n');}
    private static String header(String patch){int end=headerEnd(patch);return patch.substring(BASE_HEADER.length(),end<0?patch.length():end).trim();}
    private static String body(String patch){int end=headerEnd(patch);return end<0?"":patch.substring(end+1);}
    private static boolean hasHeader(String patch){return stripBom(patch).startsWith(BASE_HEADER);}
    private static boolean matchesBase(String base,String patch){return hasHeader(patch)&&header(stripBom(patch)).equals(fingerprint(base));}

    /** 生成补丁：空增量返回空串；否则写入当前 base 指纹头。 */
    public static String bindToBase(String base,String delta){return delta.trim().isEmpty()?"":BASE_HEADER+fingerprint(base)+"\n"+delta;}

    /** 严格校验：补丁带指纹头且与 base 不匹配时抛 {@link BaseChangedException}。 */
    public static void verifyBase(String base,String patch){
        if(hasHeader(patch)&&!matchesBase(base,patch))throw new BaseChangedException("原始 Lua 文件已变化，补丁未应用；请核对补丁或清除后重新编辑");
    }

    /** 解析补丁：base 已变化时把指纹重绑到当前 base，正文原样保留；无指纹头的补丁原样返回。
     *  重绑只改头部的指纹行，补丁正文（rawset 绝对覆盖）与 base 具体值无关，因此通常安全。 */
    public static String resolve(String base,String patch){
        String p=stripBom(patch);
        if(!p.startsWith(BASE_HEADER))return p;
        if(header(p).equals(fingerprint(base)))return p;
        return BASE_HEADER+fingerprint(base)+"\n"+body(p);
    }

    /** 严格应用（合并/校验场景）：base 不匹配直接抛 {@link BaseChangedException}。 */
    public static void applyChecked(Globals globals,LuaTable env,String base,String patch){verifyBase(base,patch);apply(globals,env,patch);}

    /** 容错应用（加载/编辑/保存校验场景）：base 变化时自动重绑指纹后应用，不再抛「已变化」；
     *  重绑后仍应用失败（补丁引用了已删除的表）时降级为日志、不阻塞。 */
    public static void applyResolving(Globals globals,LuaTable env,String base,String patch){
        if(patch.trim().isEmpty())return;
        try{
            apply(globals,env,resolve(base,patch));
        }catch(RuntimeException e){
            Log.w(TAG,"补丁应用失败，已跳过: ("+e.getMessage()+")");
        }
    }

    /** 从文件加载并应用补丁（主题/样式/键盘加载入口）。
     *  base 已变化时自动重绑指纹、应用成功后写回磁盘（修复数据）；应用失败仅记录日志、不阻塞加载。 */
    public static void applyFile(Globals globals,LuaTable env,File base) throws IOException {
        if(!base.isFile()||isPatch(base.getName()))return;
        File pf=file(base);
        if(!pf.exists())return;
        String patch=readText(pf);
        if(patch.trim().isEmpty())return;
        String resolved=resolve(readText(base),patch);
        try{
            apply(globals,env,resolved);
            if(!resolved.equals(patch)){writeText(pf,resolved);Log.w(TAG,"补丁指纹已自动适配新 base: "+base);}
        }catch(RuntimeException e){
            // 补丁引用的表已不存在等：跳过补丁，不阻塞样式加载，也不覆盖磁盘补丁。
            Log.w(TAG,"补丁应用失败，已跳过: "+base+" ("+e.getMessage()+")");
        }
    }

    /** 读取补丁，并在 base 变化时自动重绑指纹、写回磁盘（供编辑器打开时使用，保证内存与磁盘一致）。 */
    public static String loadResolved(File base) throws IOException {
        File pf=file(base);
        if(!pf.exists())return "";
        String patch=readText(pf);
        String resolved=resolve(readText(base),patch);
        if(!resolved.equals(patch)){writeText(pf,resolved);Log.w(TAG,"补丁指纹已自动适配新 base: "+base);}
        return resolved;
    }

    private static LuaValue nil(LuaValue v){return v==null?LuaValue.NIL:v;}
    private static boolean same(LuaValue a,LuaValue b){return nil(a).raweq(nil(b));}
    private static String literal(LuaValue v){
        if(v.isnil())return "nil";
        if(v.isboolean())return v.toboolean()?"true":"false";
        if(v.type()==LuaValue.TSTRING){
            String s=v.tojstring();
            if(v.raweq(LuaValue.valueOf(s))){
                StringBuilder out=new StringBuilder("\"");
                for(int i=0;i<s.length();i++){char c=s.charAt(i);if(c=='\\'||c=='\"')out.append('\\').append(c);else if(c<32||c==127)out.append(String.format(Locale.ROOT,"\\%03d",(int)c));else out.append(c);}
                return out.append('"').toString();
            }
            // 非 UTF-8 可往返的二进制字节串：逐字节转义，避免静默改码。
            if(v instanceof LuaString){
                LuaString bytes=(LuaString)v;StringBuilder out=new StringBuilder("\"");
                for(int i=0;i<bytes.m_length;i++)out.append(String.format(Locale.ROOT,"\\%03d",bytes.m_bytes[bytes.m_offset+i]&255));
                return out.append('"').toString();
            }
            throw new IllegalArgumentException("补丁无法保留字符串编码；请使用补丁源码模式");
        }
        if(v.isnumber()){double d=v.todouble();if(Double.isNaN(d))return "(0/0)";if(Double.isInfinite(d))return d>0?"(1/0)":"(-1/0)";return v.tojstring();}
        throw new IllegalArgumentException("补丁无法序列化新建的 "+v.typename()+"；请使用补丁源码模式");
    }
    private static boolean scalar(LuaValue v){return v.isnil()||v.isboolean()||v.type()==LuaValue.TSTRING||v.isnumber();}
    /** Capture original identities BEFORE executing edits. Array edits become final raw slots,
     * not replayed insert/remove operations. Existing objects (including functions) are referenced. */
    public static final class Snapshot {
        private final LuaTable root;
        private final IdentityHashMap<LuaValue,Origin> origins=new IdentityHashMap<>();
        private final IdentityHashMap<LuaTable,State> states=new IdentityHashMap<>();
        private final ArrayList<LuaTable> tables=new ArrayList<>();
        private static final class Origin {final LuaTable parent;final LuaValue key;final boolean meta;Origin(LuaTable p,LuaValue k,boolean m){parent=p;key=k;meta=m;}}
        private static final class State {final LinkedHashMap<LuaValue,LuaValue> entries=new LinkedHashMap<>();final LuaValue meta;State(LuaTable t){meta=nil(t.getmetatable());for(LuaValue k:t.keys())entries.put(k,t.rawget(k));}}
        public Snapshot(LuaTable root){this.root=root;visit(root,new Origin(null,null,false));}
        private void visit(LuaValue value,Origin o){
            if(scalar(value)||origins.containsKey(value))return;
            origins.put(value,o);if(!value.istable())return;
            LuaTable t=value.checktable();State state=new State(t);states.put(t,state);tables.add(t);
            for(Map.Entry<LuaValue,LuaValue> e:state.entries.entrySet())if(scalar(e.getKey()))visit(e.getValue(),new Origin(t,e.getKey(),false));
            if(!state.meta.isnil())visit(state.meta,new Origin(t,null,true));
        }
        public String delta(){return new Writer().build();}
        private final class Writer {
            final IdentityHashMap<LuaValue,Integer> refs=new IdentityHashMap<>();
            final IdentityHashMap<LuaTable,Boolean> seen=new IdentityHashMap<>();
            final StringBuilder declarations=new StringBuilder(),writes=new StringBuilder(),metas=new StringBuilder();
            String ref(LuaValue v){
                if(scalar(v))return literal(v);
                if(v==root)return "root";
                Integer i=refs.get(v);if(i!=null)return "r["+i+"]";
                Origin o=origins.get(v);String expr;
                if(o!=null){String parent=ref(o.parent);expr=o.meta?"getmetatable("+parent+")":"rawget("+parent+","+literal(o.key)+")";}
                else if(v.istable())expr="{}";
                else throw new IllegalArgumentException("补丁无法安全保存新建的 "+v.typename());
                i=refs.size()+1;refs.put(v,i);String name="r["+i+"]";declarations.append(name).append(" = ").append(expr).append('\n');return name;
            }
            void walk(LuaTable t){
                if(seen.put(t,true)!=null)return;
                State before=states.get(t),after=new State(t);
                if(before!=null)for(Map.Entry<LuaValue,LuaValue> e:before.entries.entrySet())if(t.rawget(e.getKey()).isnil())write(t,e.getKey(),LuaValue.NIL);
                for(Map.Entry<LuaValue,LuaValue> e:after.entries.entrySet()){
                    LuaValue v=e.getValue();if(before==null||!same(before.entries.get(e.getKey()),v))write(t,e.getKey(),v);
                    if(v.istable())walk(v.checktable());
                }
                if(!same(before==null?LuaValue.NIL:before.meta,after.meta))metas.append("setmetatable(").append(ref(t)).append(',').append(ref(after.meta)).append(")\n");
                if(after.meta.istable())walk(after.meta.checktable());
            }
            void write(LuaTable t,LuaValue key,LuaValue value){writes.append("rawset(").append(ref(t)).append(',').append(literal(key)).append(',').append(ref(value)).append(")\n");}
            String build(){walk(root);if(writes.length()==0&&metas.length()==0)return "";return "-- Trime editor: managed sidecar; final differences from base\nlocal root = ...\nlocal r = {}\n"+declarations+writes.toString()+metas;}
        }
    }
}
