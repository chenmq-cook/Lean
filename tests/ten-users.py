"""Isolated HTTP integration. Set LEAN_BACKEND to a trusted local Lean service module."""
import os, tempfile, threading, time, statistics, json, http.client, importlib.util, uuid, sys, secrets
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
def test(home):
    os.environ.update(LEAN_STATE_DIR=home,LEAN_RECORD_MUTATION_V1='1',LEAN_SSE_HEARTBEAT='0.5')
    spec=importlib.util.spec_from_file_location('lean_test_server',os.environ['LEAN_BACKEND'])
    mod=importlib.util.module_from_spec(spec);sys.modules[spec.name]=mod;spec.loader.exec_module(mod)
    mod.init(allow_migration=True)
    names=['case_user_%02d'%i for i in range(11)]
    secret=secrets.token_urlsafe(20)
    with mod.transaction():
        state=mod.get_auth()
        for name in names:
            salt,h=mod.hash_password(secret)
            mod.new_account(state,name,name,salt,h)
            data={'version':3,**{k:[] for k in ('meals','exercises','weights','customFoods','customExercises','favorites','feed')}}
            mod.write_json(mod.user_file(name),{'revision':7,'data':data})
        mod.commit_auth(state)
    server=mod.Server(('127.0.0.1',0),mod.H)
    thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
    def http_call(path,body=None,token=None):
        conn=http.client.HTTPConnection('127.0.0.1',server.server_port,timeout=20)
        try:
            headers={'Content-Type':'application/json'}
            if token:headers['Authorization']='Bearer '+token
            conn.request('GET' if body is None else 'POST',path,json.dumps(body) if body is not None else None,headers)
            res=conn.getresponse()
            doc=json.loads(res.read())
            return res.status,doc
        finally:conn.close()
    def login(name,i):
        status,reply=http_call('/api/auth/login',{'username':name,'password':secret,'device_name':'test-%s'%i})
        if status==429:return None
        assert status==200,status
        return reply['session_token']
    def row(i):
        return dict(id=str(uuid.uuid4()),date='2026-12-18',name='test'+str(i),kcal=50+i,minutes=10)
    def op(r,base,expected=None):
        d=dict(op_id=str(uuid.uuid4()),entity='exercises',op='upsert' if r else 'delete',expected=expected,base_revision=base,id=(r or expected)['id'])
        if r:d['row']=r
        return d
    def batch(label,fn):
        barrier=threading.Barrier(10)
        def one(i):
            barrier.wait(timeout=15);start=time.perf_counter()
            result=fn(i)
            return result,round(1000*(time.perf_counter()-start))
        with ThreadPoolExecutor(10) as pool:out=list(pool.map(one,range(10)))
        times=[ms for x,ms in out]
        print(label,'median_ms',statistics.median(times),'max_ms',max(times),flush=True)
        return [x for x,ms in out]
    def read(t):
        status,d=http_call('/api/data',token=t)
        if status==429:return None
        assert status==200,status
        return d
    def write(t,b):return http_call('/api/data/records/mutate',b,t)
    try:
        users=batch('independent-login',lambda i:login(names[i],i))
        print('burst throttled',users.count(None),'of 10',flush=True)
        # Normal setup for the data benchmark, no automatic retry loop.
        time.sleep(2)
        for i in range(10):
            if not users[i]:users[i]=login(names[i],i)
        assert all(users)
        rows=[row(i) for i in range(10)]
        def cycle(i):
            t=users[i];r=rows[i];edited={**r,'kcal':201+i}
            req=op(r,7)
            first=write(t,req);assert first[0]==200,first[0]
            assert write(t,req)==first
            assert read(t)['data']['exercises']==[r]
            assert write(t,op(edited,8,r))[0]==200
            assert read(t)['data']['exercises']==[edited]
            assert write(t,op(None,9,edited))[0]==200
            final=read(t)
            assert final['revision']==10 and not final['data']['exercises']
            assert final['data']['_tombstones']==[dict(entity='exercises',id=r['id'])]
        batch('independent-add-retry-read-edit-read-delete-read',cycle)
        print('PASS ten isolated accounts with update, replay and explicit delete')
        same=[login(names[10],i) for i in range(10)]
        assert all(same)
        adds=batch('shared-add',lambda i:write(same[i],op(rows[i],7)))
        assert all(x[0]==200 for x in adds),[x[0] for x in adds]
        head=read(same[0])
        assert head['revision']==17 and set(r['id'] for r in head['data']['exercises'])==set(r['id'] for r in rows)
        results=batch('shared-edit-same-id',lambda i:write(same[i],op({**rows[0],'kcal':501+i},17,rows[0])))
        assert sorted(x[0] for x in results)==[200]+[409]*9,[x[0] for x in results]
        final=read(same[0]);assert final['revision']==18 and len(final['data']['exercises'])==10
        print('PASS shared ledger retained 10 additions, same-id races 1 accepted, 9 conflicts')
    finally:
        server.shutdown();server.server_close();thread.join(timeout=5)
if __name__=='__main__':
    with tempfile.TemporaryDirectory(prefix='lean-10-') as home:test(home)

