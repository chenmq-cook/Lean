'use strict'
// Private Windows 1.5.18 channel. Fixed, reviewed Lean R1 HTTPS contract.
const {checkServerIdentity,rootCertificates}=require('node:tls')
const host='lean.anthjail.de5.net'
const ca=Object.freeze([...rootCertificates])
const contract=Object.freeze({
  identity:'owner-id-v1',
  password_recovery:true,
  password_change:true,
  session_refresh:true
})
module.exports=Object.freeze({
  enabled:true,host,contract,
  tls(){return {protocol:'https:',host,hostname:host,port:443,servername:host,
    minVersion:'TLSv1.2',rejectUnauthorized:true,ca,
    checkServerIdentity:(_peer,certificate)=>checkServerIdentity(host,certificate)}}
})
