package cn.lean.journal;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The wire must not accept permissive Android JSON extensions or duplicate identity keys. */
final class R1Json {
    private final String s;
    private int pos, nodes;
    private R1Json(String text) { s=text; }
    static Map<String,Object> object(byte[] bytes) throws IOException {
        String t=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        R1Json p=new R1Json(t);
        Object value=p.value(0);
        p.space();
        if(p.pos!=t.length()||!(value instanceof Map))throw invalid();
        return map(value);
    }
    @SuppressWarnings("unchecked")
    static Map<String,Object> map(Object o) { return (Map<String,Object>)o; }
    private static IOException invalid(){return new IOException("Invalid R1 JSON");}
    private boolean eat(char ch){if(pos<s.length()&&s.charAt(pos)==ch){pos++;return true;}return false;}
    private void space(){while(pos<s.length())switch(s.charAt(pos)){
        case ' ':case '\t':case '\n':case '\r':pos++;break;default:return;}}
    private boolean digit(){return pos<s.length()&&s.charAt(pos)>='0'&&s.charAt(pos)<='9';}
    private Object value(int depth) throws IOException {
        if(depth>48||++nodes>350000)throw invalid();
        space();
        if(eat('{')){
            Map<String,Object> o=new LinkedHashMap<>();space();
            if(eat('}'))return Collections.unmodifiableMap(o);
            do{space();String key=quoted();space();if(!eat(':')||o.containsKey(key))throw invalid();
                o.put(key,value(depth+1));space();}while(eat(','));
            if(!eat('}'))throw invalid();return Collections.unmodifiableMap(o);
        }
        if(eat('[')){
            ArrayList<Object> a=new ArrayList<>();space();
            if(eat(']'))return Collections.unmodifiableList(a);
            do{a.add(value(depth+1));space();}while(eat(','));
            if(!eat(']'))throw invalid();return Collections.unmodifiableList(a);
        }
        if(pos>=s.length())throw invalid();
        if(s.charAt(pos)=='"')return quoted();
        if(s.startsWith("true",pos)){pos+=4;return Boolean.TRUE;}
        if(s.startsWith("false",pos)){pos+=5;return Boolean.FALSE;}
        if(s.startsWith("null",pos)){pos+=4;return null;}
        int start=pos;eat('-');
        if(!digit())throw invalid();
        if(eat('0')){if(digit())throw invalid();}else while(digit())pos++;
        boolean integral=true;
        if(eat('.')){integral=false;if(!digit())throw invalid();while(digit())pos++;}
        if(eat('e')||eat('E')){integral=false;if(!eat('+'))eat('-');if(!digit())throw invalid();while(digit())pos++;}
        if(pos-start>96)throw invalid();
        try{
            String n=s.substring(start,pos);
            if(integral){try{return Long.parseLong(n);}catch(NumberFormatException e){return new BigInteger(n);}}
            BigDecimal d=new BigDecimal(n);
            if(Math.abs((long)d.scale())>10000)throw invalid();
            return d;
        }catch(NumberFormatException e){throw invalid();}
    }
    private String quoted() throws IOException {
        if(!eat('"'))throw invalid();
        StringBuilder b=new StringBuilder();
        while(pos<s.length()){
            char c=s.charAt(pos++);
            if(c=='"'){validateSurrogates(b);return b.toString();}
            if(c<32)throw invalid();
            if(c!='\\'){b.append(c);continue;}
            if(pos>=s.length())throw invalid();
            switch(s.charAt(pos++)){
                case '"':b.append('"');break;case '\\':b.append('\\');break;case '/':b.append('/');break;
                case 'b':b.append('\b');break;case 'f':b.append('\f');break;case 'n':b.append('\n');break;
                case 'r':b.append('\r');break;case 't':b.append('\t');break;
                case 'u':
                    if(pos+4>s.length())throw invalid();
                    int n=0;
                    for(int i=0;i<4;i++){char h=s.charAt(pos++);int d=h>='0'&&h<='9'?h-'0':h>='a'&&h<='f'?h-'a'+10:h>='A'&&h<='F'?h-'A'+10:-1;
                        if(d<0)throw invalid();n=n*16+d;}
                    b.append((char)n);break;
                default:throw invalid();
            }
        }
        throw invalid();
    }
    private static void validateSurrogates(CharSequence b) throws IOException {
        for(int i=0;i<b.length();i++){
            char c=b.charAt(i);
            if(Character.isHighSurrogate(c)){if(i+1>=b.length()||!Character.isLowSurrogate(b.charAt(++i)))throw invalid();}
            else if(Character.isLowSurrogate(c))throw invalid();
        }
    }
    static byte[] bytes(Object value,int limit) throws IOException {
        StringBuilder out=new StringBuilder();
        encode(out,value,limit,0,new int[1]);
        byte[] b=out.toString().getBytes(StandardCharsets.UTF_8);
        if(b.length>limit)throw invalid();return b;
    }
    private static void encode(StringBuilder b,Object o,int max,int depth,int[] nodes)throws IOException{
        if(depth>48||b.length()>max||++nodes[0]>350000)throw invalid();
        if(o==null)b.append("null");
        else if(o instanceof String)writeString(b,(String)o,max);
        else if(o instanceof char[])writeString(b,java.nio.CharBuffer.wrap((char[])o),max);
        else if(o instanceof Boolean||o instanceof Byte||o instanceof Short||o instanceof Integer||o instanceof Long||o instanceof BigInteger)b.append(o);
        else if(o instanceof BigDecimal){if(Math.abs((long)((BigDecimal)o).scale())>10000)throw invalid();b.append(o);}
        else if(o instanceof Double||o instanceof Float){if(!Double.isFinite(((Number)o).doubleValue()))throw invalid();b.append(o);}
        else if(o instanceof Map){
            b.append('{');boolean first=true;
            for(Map.Entry<?,?> e:((Map<?,?>)o).entrySet()){
                if(!(e.getKey() instanceof String))throw invalid();if(!first)b.append(',');first=false;
                writeString(b,(String)e.getKey(),max);b.append(':');encode(b,e.getValue(),max,depth+1,nodes);
            }b.append('}');
        }else if(o instanceof List){
            b.append('[');boolean first=true;
            for(Object x:(List<?>)o){if(!first)b.append(',');first=false;encode(b,x,max,depth+1,nodes);}b.append(']');
        }else throw invalid();
        if(b.length()>max)throw invalid();
    }
    private static void writeString(StringBuilder b,CharSequence s,int max)throws IOException{
        if(s.length()>max-b.length())throw invalid();validateSurrogates(s);b.append('"');
        for(int i=0;i<s.length();i++){
            char c=s.charAt(i);
            if(c=='"'||c=='\\')b.append('\\').append(c);
            else if(c<32){String hex="0123456789abcdef";b.append("\\u00").append(hex.charAt(c>>>4)).append(hex.charAt(c&15));}
            else b.append(c);
            if(b.length()>max)throw invalid();
        }b.append('"');
    }
}
