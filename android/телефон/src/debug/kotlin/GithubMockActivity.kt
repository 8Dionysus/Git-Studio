package work.maister.gitstudio

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.Modifier
import org.json.JSONArray
import org.json.JSONObject

/** Debug-only synthetic UI surface; no requests leave this Activity. */
class GithubMockActivity:ComponentActivity(){
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState);enableEdgeToEdge()
        val mock=object:GithubTransport{
            var poll=0
            override fun post(path:String,fields:Map<String,String>):JSONObject =
                when(path){
                    "/login/device/code"->JSONObject().put("device_code","QA_DEVICE".repeat(5))
                        .put("user_code","TEST-CODE").put("verification_uri",DEVICE_URI).put("expires_in",900).put("interval",5)
                    else->if(++poll==1)JSONObject().put("error","authorization_pending")else
                        JSONObject().put("access_token","ghu_"+"DEMO".repeat(10)).put("refresh_token","ghr_"+"DEMO".repeat(10))
                            .put("token_type","bearer").put("expires_in",28800).put("refresh_token_expires_in",15897600)
                }
            override fun get(path:String,token:String?):Any=when{
                path=="/user"->JSONObject().put("login","mock-fixture").put("followers",1).put("following",2).put("public_repos",1)
                path.startsWith("/users/")->JSONArray(listOf(JSONObject().put("id",1).put("name","Public Fixture")
                    .put("full_name","mock-fixture/public-fixture").put("private",false).put("stargazers_count",1)
                    .put("description","Synthetic public").put("language","Kotlin").put("default_branch","main")))
                path.startsWith("/user/installations?")->JSONObject().put("total_count",1)
                    .put("installations",JSONArray(listOf(JSONObject().put("id",1).put("permissions",JSONObject().put("metadata","read")))))
                else->JSONObject().put("total_count",1).put("repositories",JSONArray(listOf(JSONObject().put("id",2)
                    .put("name","Private Fixture").put("full_name","mock-fixture/private-fixture").put("private",true).put("stargazers_count",0)
                    .put("language","Rust").put("default_branch","main"))))
            }
        }
        val api=GithubApi("Iv1.syntheticfixture",mock)
        setContent{Look{Box(Modifier.fillMaxSize().systemBarsPadding()){GithubScreen(api,"debug-ui-mock")}}}
    }
}
