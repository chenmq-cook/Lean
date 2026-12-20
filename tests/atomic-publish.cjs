'use strict'
const assert=require('node:assert/strict'),fs=require('node:fs')
const publish=require('../windows/main/atomic-publish')
const orig=fs.renameSync
let count=0
try{
 if(process.platform==='win32'){
  fs.renameSync=(s,d)=>{assert.deepEqual([s,d],['staged','active'])
    if(++count<3)throw Object.assign(Error('busy'),{code:'EPERM'})}
  publish('staged','active');assert.equal(count,3)
  count=0
  fs.renameSync=()=>{count++;throw Object.assign(Error('busy'),{code:'EBUSY'})}
  assert.throws(()=>publish('staged','active'),{code:'EBUSY'});assert.equal(count,5)
  console.log('PASS transient file lock recovered and persistent lock propagated')
 }
 count=0
 fs.renameSync=()=>{count++;throw Object.assign(Error('full'),{code:'ENOSPC'})}
 assert.throws(()=>publish('staged','active'),{code:'ENOSPC'});assert.equal(count,1)
 console.log('PASS storage exhaustion fails without retry')
}finally{fs.renameSync=orig}
