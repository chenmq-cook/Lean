'use strict'
const fs=require('node:fs')
// Windows can briefly deny replacement while a reader is releasing its
// handle. Retry only the same atomic operation. No unlink/copy fallback.
const signal=new Int32Array(new SharedArrayBuffer(4))
const waits=[5,15,35,65]
function publish(source,destination){
  for(let n=0;;n++){
    try{return fs.renameSync(source,destination)}
    catch(error){
      if(process.platform!=='win32'||n>=waits.length||
         !['EPERM','EBUSY','EACCES'].includes(error.code))throw error
      Atomics.wait(signal,0,0,waits[n])
    }
  }
}
module.exports=publish
