const assert = require('node:assert/strict');
const project = 'demo-fridge';
const root = 'http://' + process.env.FIRESTORE_EMULATOR_HOST +
    '/v1/projects/' + project + '/databases/(default)/documents/households/family/';
const email = 'member@example.com';
const event = 'events/aaaaaaaa-aaaa-4aaa-aaaa-aaaaaaaaaaaa';
function token(email, verified=true) {
    const now = Math.floor(Date.now()/1000);
    const claims = {sub:email, user_id:email, aud:project, iss:'https://securetoken.google.com/'+project,
        email, email_verified:verified, iat:now, exp:now+3600, auth_time:now, firebase:{sign_in_provider:'google.com'}};
    return [JSON.stringify({alg:'none',typ:'JWT'}),JSON.stringify(claims)]
        .map(s=>Buffer.from(s).toString('base64url')).join('.')+'.';
}
async function request(path, auth, method='GET', fields) {
    const response = await fetch(root+path,{method,headers:{
        ...(auth ? {Authorization:'Bearer '+auth} : {}),'Content-Type':'application/json'
    },body:fields ? JSON.stringify({fields}) : undefined});
    return response.status;
}
(async()=>{
    const member = token(email), outsider = token('outsider@example.com');
    const fields = {event:{stringValue:'{"id":"example"}'}};
    assert.equal(await request('members/'+email,'owner','PATCH',{enabled:{booleanValue:true}}),200);
    assert.equal(await request(event,member,'PATCH',fields),200);
    assert.equal(await request(event,member),200);
    assert.equal(await request(event,member,'PATCH',fields),200);
    for (const denied of [null,outsider,token(email,false)]) {
        assert.equal(await request(event,denied),403);
        assert.equal(await request(event,denied,'PATCH',fields),403);
    }
    assert.equal(await request('members/outsider@example.com',outsider,'PATCH',{enabled:{booleanValue:true}}),403);
    assert.equal(await request(event,member,'PATCH',{event:{stringValue:'changed'}}),403);
    assert.equal(await request(event,member,'DELETE'),403);
    assert.equal(await request('members/'+email,'owner','DELETE'),200);
    assert.equal(await request(event,member),403);
})().catch(error=>{console.error(error);process.exitCode=1;});
