'use strict'
const https=require('node:https')
const endpoint=require('./rc-endpoint')
const HOST=endpoint.host
const MAX=8192
const HEARTBEAT_LIMIT=65000
const CONNECT_LIMIT=10000
const revision=n=>Number.isSafeInteger(n)&&n>=0
const validToken=s=>typeof s==='string'&&s.length>=16&&s.length<=4096&&/^[A-Za-z0-9._~+/-]+=*$/.test(s)
const error=(kind,status)=>Object.assign(Error('Lean stream '+kind),{kind,status})
function parser(deliver,frame=()=>{}){
  let pending='',event='',data='',fields=0
  const decoder=new TextDecoder('utf-8',{fatal:true,ignoreBOM:false})
  function line(value){
    if(!value){
      if(event==='ledger.changed'&&data){
        const parsed=JSON.parse(data)
        if(!parsed||!revision(parsed.revision)||!Array.isArray(parsed.entities)||parsed.entities.length>64||
          !parsed.entities.every(x=>typeof x==='string'&&x.length<=100)||
          (parsed.origin_device!==null&&(typeof parsed.origin_device!=='string'||parsed.origin_device.length>256)))throw error('protocol')
        // Invalidation hint only; never send supplied entities or device name to renderer.
        frame();deliver(parsed.revision)
      }
      event='';data='';fields=0
    }else if(value[0]===':')frame()
    else {
      if(++fields>128)throw error('size')
      const i=value.indexOf(':'),name=i<0?value:value.slice(0,i)
      const body=i<0?'':value.slice(i+1).replace(/^ /,'')
      if(name==='event')event=body
      if(name==='data'){
        data+=(data?'\n':'')+body
        if(data.length>MAX)throw error('size')
      }
    }
  }
  return b=>{
    pending+=decoder.decode(b,{stream:true})
    for(let i=pending.search(/[\r\n]/);i!==-1;i=pending.search(/[\r\n]/)){
      if(i>MAX)throw error('size')
      if(pending[i]==='\r'&&i===pending.length-1)break
      line(pending.slice(0,i))
      pending=pending.slice(i+(pending[i]==='\r'&&pending[i+1]==='\n'?2:1))
    }
    if(pending.length>MAX)throw error('size')
  }
}
// No EventSource in the renderer: authorization never crosses IPC, and the
// event endpoint cannot be supplied by preferences, redirect or the server.
function open({token,since,signal,onReady,onOpen=()=>{},onRevision,request=https.request,
  heartbeatLimit=HEARTBEAT_LIMIT,connectLimit=CONNECT_LIMIT}){
  return new Promise((resolve,reject)=>{
    if(!endpoint.enabled||!validToken(token)||!revision(since))return reject(error('protocol'))
    if(signal.aborted)return resolve()
    let req,res,timer,done=false
    const finish=err=>{
      if(done)return
      done=true
      clearTimeout(timer)
      signal.removeEventListener('abort',cancel)
      res?.destroy();req?.destroy()
      if(err)reject(err);else resolve()
    }
    const cancel=()=>finish()
    const timed=ms=>{clearTimeout(timer);timer=setTimeout(()=>finish(error('network')),ms)}
    signal.addEventListener('abort',cancel,{once:true})
    timed(connectLimit)
    try{
      req=request({...endpoint.tls(),method:'GET',path:'/api/events?since_revision='+since,
        minVersion:'TLSv1.2',rejectUnauthorized:true,agent:false,
        headers:{Authorization:'Bearer '+token,Accept:'text/event-stream','Cache-Control':'no-cache',
          'Accept-Encoding':'identity','User-Agent':'Lean-Windows-Sync/1.5.17'}},r=>{
        res=r
        r.on('error',()=>finish(error('network')))
        if(done)return r.destroy()
        if(r.statusCode===401||r.statusCode===403)return finish(error('auth',r.statusCode))
        if(r.statusCode===404||r.statusCode===405||r.statusCode===501)return finish(error('unsupported',r.statusCode))
        if(r.statusCode!==200||!/^text\/event-stream(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?$/i.test(r.headers['content-type']||'')||
            (r.headers['content-encoding']||'identity')!=='identity')return finish(error('protocol',r.statusCode))
        let ready=false
        const consume=parser(onRevision,()=>{
          timed(heartbeatLimit)
          if(!ready){ready=true;onReady()}
        })
        onOpen()
        timed(heartbeatLimit)
        r.on('data',bytes=>{
          if(done)return
          try{consume(bytes)}catch(e){finish(error(e.kind||'protocol'))}
        })
        r.on('end',()=>finish(error('network')))
        r.on('close',()=>finish(error('network')))
      })
      req.on('error',()=>finish(error('network')))
      req.on('upgrade',(_,socket)=>{socket.destroy();finish(error('protocol'))})
      req.end()
    }catch{finish(error('network'))}
  })
}
module.exports={open,parser,HOST}
