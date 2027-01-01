// JVM test of compiled production GithubApi/DeviceCode classes. Only error
// branches are exercised, so the SDK android.jar is used for type signatures,
// not Android implementation. Debug instrumentation tests success/denial.
package work.maister.gitstudio;
import java.net.SocketTimeoutException;
import java.util.Map;
import javax.net.ssl.SSLHandshakeException;
import org.json.JSONObject;
public final class PollRecoveryHost {
    @SuppressWarnings("unchecked")
    static <T extends Throwable> void fail(Throwable e) throws T { throw (T)e; }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static final class Fixture implements GithubTransport {
        Exception error;
        int calls;
        public JSONObject post(String path, Map<String,String> fields) {
            check(path.equals("/login/oauth/access_token"));
            check(fields.get("device_code").equals("synthetic_device_code_only"));
            calls++;
            PollRecoveryHost.<RuntimeException>fail(error);
            throw new AssertionError();
        }
        public Object get(String path,String token){ throw new AssertionError(); }
    }
    static long retry(GithubApi api,DeviceCode d){
        return ((PollResult.Retry)api.poll(d)).getInterval();
    }
    public static void main(String[] args) {
        Fixture fixture=new Fixture();
        long[] now={1000};
        GithubApi api=new GithubApi("Iv1.syntheticfixture",fixture,()->now[0]);
        DeviceCode d=new DeviceCode("synthetic_device_code_only","ABCD-EFGH",1900,5);
        fixture.error=new SocketTimeoutException();
        check(retry(api,d)==10 && d.nextDelay()==10);
        fixture.error=new HttpFailure(503,35L);
        check(retry(api,d)==35 && d.nextDelay()==35);
        fixture.error=new SocketTimeoutException();
        check(retry(api,d)==70 && retry(api,d)==120 && retry(api,d)==120);
        fixture.error=new HttpFailure(503,900L);
        check(retry(api,d)==900 && d.nextDelay()==900);
        fixture.error=new HttpFailure(403,null);
        try { api.poll(d); throw new AssertionError(); }
        catch (Throwable e) { check(e instanceof HttpFailure && ((HttpFailure)e).getStatus()==403); }
        fixture.error=new SSLHandshakeException("synthetic certificate failure");
        try { api.poll(d); throw new AssertionError(); }
        catch (Throwable e) { check(e instanceof SSLHandshakeException); }
        int calls=fixture.calls;now[0]=1900;
        try { api.poll(d); throw new AssertionError(); }
        catch(Throwable e) { check(e instanceof GithubFailure && ((GithubFailure)e).getKind().equals("expired_token")); }
        check(calls==fixture.calls);
        System.out.println("PASS compiled production poll recovery: timeout, 503 Retry-After, backoff cap, terminal permission/TLS refusal, no request after expiry");
    }
}
