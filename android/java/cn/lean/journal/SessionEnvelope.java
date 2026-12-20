package cn.lean.journal;

import java.io.*;
import java.time.Instant;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class SessionEnvelope {
    static byte[] encode(SecretKey key,String owner,NativeSessionAuthority.Session s)throws Exception {
        if(!owner.equals(s.owner)||s.token.length()>4096)throw new IOException();
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(data)){out.writeUTF(s.token);out.writeUTF(s.expires.toString());}
        byte[] plain=data.toByteArray();
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key);
        byte[] iv=c.getIV(); if(iv==null||iv.length!=12)throw new IOException();
        c.updateAAD(("lean.rebuild.session.v1:"+owner).getBytes(StandardCharsets.UTF_8));
        try{
            byte[] encrypted=c.doFinal(plain);
            byte[] result=Arrays.copyOf(iv,iv.length+encrypted.length);
            System.arraycopy(encrypted,0,result,iv.length,encrypted.length);
            return result;
        }finally{Arrays.fill(plain,(byte)0);}
    }
    static NativeSessionAuthority.Session decode(SecretKey key,String owner,byte[] blob)throws Exception{
        if(blob.length<29||blob.length>18000)throw new IOException();
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,blob,0,12));
        c.updateAAD(("lean.rebuild.session.v1:"+owner).getBytes(StandardCharsets.UTF_8));
        byte[] plain=c.doFinal(blob,12,blob.length-12);
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(plain))){
            String token=in.readUTF(); Instant expiry=Instant.parse(in.readUTF());
            if(in.read()!=-1||token.isEmpty()||token.length()>4096)throw new IOException();
            return new NativeSessionAuthority.Session(owner,token,expiry);
        }finally{Arrays.fill(plain,(byte)0);}
    }
}
