package io.github.cheryvehiclesdk

import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.text.SimpleDateFormat
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class STSPException(val code: String,val serverMessage: String,val extMessage: String): Exception("STSP business error")
internal class STSP(private val config: JSONObject) {
    private var binding: List<String>?=null
    private var auth: JSONObject?=null
    private val random=SecureRandom()
    private fun decode(value: String): ByteArray = Base64.getDecoder().decode(value.filterNot { it in " \t\r\n" })
    private fun rsaKey()=KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(config.getString("public_key_base64"))))
    private fun rsa(text: String): String {val cipher=Cipher.getInstance("RSA/ECB/PKCS1Padding");cipher.init(Cipher.ENCRYPT_MODE,rsaKey());return Base64.getEncoder().encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))}
    private fun recover(text: String): JSONObject {
        val raw=decode(text);if(raw.isEmpty() || raw.size%256!=0)throw CheryException("protocol")
        val cipher=Cipher.getInstance("RSA/ECB/PKCS1Padding");cipher.init(Cipher.DECRYPT_MODE,rsaKey())
        val out=java.io.ByteArrayOutputStream();for(i in raw.indices step 256)out.write(cipher.doFinal(raw.copyOfRange(i,i+256)))
        return JSONObject(out.toString("UTF-8"))
    }
    internal fun aesKey(value: String): ByteArray=MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}.substring(8,24).toByteArray(Charsets.UTF_8)
    internal fun aes(bytes: ByteArray,key: ByteArray,encrypt: Boolean): ByteArray {val c=Cipher.getInstance("AES/ECB/PKCS5Padding");c.init(if(encrypt)Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"));return c.doFinal(bytes)}
    private fun request(path: String,body: JSONObject,token: String,key: ByteArray?,http: (String,Map<String,String>,String)->JSONObject): Any? {
        val app=config.getString("app_id");val plain=body.toString();val alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val fields=sortedMapOf("apiCode" to path,"appId" to app,"body" to plain,"randomstr" to (1..32).map{alphabet[random.nextInt(alphabet.length)]}.joinToString(""),"transationid" to app+SimpleDateFormat("yyyyMMddHHmmss",Locale.ROOT).format(Date())+(1..8).map{random.nextInt(10)}.joinToString(""),"timestamp" to System.currentTimeMillis().toString())
        val canonical=fields.entries.joinToString(""){it.key+"="+it.value.trim()+"&"}+"secretKey="+config.getString("app_secret")
        val wire=JSONObject();fields.forEach{(k,v)->wire.put(k,v)};wire.put("sign",Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))).uppercase(Locale.ROOT));wire.put("body",if(key==null)rsa(plain) else Base64.getEncoder().encodeToString(aes(plain.toByteArray(Charsets.UTF_8),key,true)))
        val brand=config.getString("brand");val response=http(config.getString("base_url").trimEnd('/')+path,mapOf("Content-Type" to "application/json","Access_token" to token,"channelCode" to brand,"channel_code" to brand,"X-BIZ-BRAND" to brand),wire.toString())
        if(response.optString("status")!="SUCCEED" || response.optString("errorCode")!="200")throw STSPException(response.optString("errorCode"),response.optString("errorMessage"),response.optString("extMessage"))
        val encoded=response.opt("body") as? String ?: throw CheryException("protocol")
        return if(key==null)recover(encoded) else org.json.JSONTokener(String(aes(decode(encoded),key,false),Charsets.UTF_8)).nextValue()
    }
    fun read(path: String,vin: String,token: String,user: String,device: String,http: (String,Map<String,String>,String)->JSONObject,extra: JSONObject=JSONObject(),ticket: CommandTicket?=null): Any? {
        if(listOf(token,user,device).any{it.isEmpty() || it.any{c->c.code<32||c.code==127}})throw CheryException("authentication")
        val id=listOf(token,user,device)
        if(binding!=id || auth==null){binding=null;auth=null;val v=request("/app-vehicle/v1/appKey/sdkAuth",JSONObject().put("userId",user).put("phoneSn",device).put("osType","ANDROID").put("osVersion","33").put("deviceToken",""),token,null,http) as? JSONObject ?: throw CheryException("protocol");if(listOf("userId","aesKey","rsaPubKey").any{v.optString(it).isEmpty()})throw CheryException("protocol");auth=v;binding=id}
        val a=auth!!;val body=JSONObject(extra.toString()).put("userId",a.getString("userId")).put("vin",vin)
        try { return request(path,body,token,aesKey(a.getString("aesKey")),http) } catch(e: STSPException) {throw e} catch(e: Exception) {
            if(ticket==null || (e is CheryException && (e.kind=="authentication" || (e.kind=="http" && (e.code.toIntOrNull() ?: 500)<500))))throw e
            throw CheryException("uncertain",ticket=ticket)
        }
    }
    companion object {
        fun sendId(ack: JSONObject,ticket: CommandTicket): String {
            val id=ack.opt("sendId") as? String ?: throw CheryException("uncertain",ticket=ticket)
            if(id=="0" || id.isBlank() || id.any{it.code<32||it.code==127})throw CheryException("uncertain",ticket=ticket)
            return id
        }
        fun rawBody(command: JSONObject,modelCode: String="KX65EV",pcode: String=""): JSONObject {
            fun valid(s: String,empty: Boolean=false)= (empty || s.isNotBlank()) && s.toByteArray(Charsets.UTF_8).size<=128 && s.none{it.code<32||it.code==127}
            var count=0
            fun node(v: JSONObject,depth: Int) {
                count++;require(depth<=8&&count<=128&&v.keys().asSequence().all{it !in setOf("userId","vin","path") && Regex("[A-Za-z][A-Za-z0-9_]{0,63}").matches(it)}&&v.opt("code") is String&&valid(v.getString("code")))
                for(key in v.keys().asSequence().filter{it!="extCmd"}){val x=v.opt(key);require(x !is JSONObject&&x !is org.json.JSONArray);if(x is Number)require(x.toDouble().isFinite())}
                if(v.has("extCmd")){val x=v.get("extCmd") as? org.json.JSONArray ?: throw IllegalArgumentException();require(x.length() in 1..32);for(i in 0 until x.length())node(x.optJSONObject(i) ?: throw IllegalArgumentException(),depth+1)}
            }
            require(valid(modelCode)&&valid(pcode,true)&&command.toString().toByteArray(Charsets.UTF_8).size<=65536);node(command,0)
            return JSONObject().put("modelCode",modelCode).put("pcode",pcode).put("command",JSONObject(command.toString()))
        }
        fun control(action: String,p: JSONObject): JSONObject {
            if(action=="air"&&p.has("frontDefrosting")){require(p.length()==1);val value=p.opt("frontDefrosting");require(value=="0"||value=="1");return rawBody(JSONObject().put("code","DEFROSTING").put("value",if(value=="0")2 else 1))}

            val cmd=JSONObject()
            fun set(code: String,value: Any){cmd.put("code",code).put("value",value)}
            when(action){
                "lock","unlock"->{val mode=if(action=="unlock") "1" else p.optString("lockType","0");if(mode !in listOf("0","1"))throw CheryException("unsupported");set("Fortification",mode)}
                "engine_start","engine_stop","engine"->{val mode=when(action){"engine_start"->"1";"engine_stop"->"0";else->p.optString("controlType")};if(mode !in listOf("0","1"))throw CheryException("unsupported");set("StartVehicle",if(mode=="1")1 else 2)}
                "tailgate"->{val mode=p.optString("controlType");if(mode !in listOf("0","1"))throw CheryException("unsupported");set("TRUNK_DOOR",if(mode=="1")1 else 2)}
                "window_close","window_vent"->set("WINDOW_ALL",if(action=="window_close")2 else 1)
                "window_open"->{cmd.put("code","WinSkylight");val ext=org.json.JSONArray();for(code in listOf("leftBackWindow","rightBackWindow","leftFrontWindow","rightFrontWindow"))ext.put(JSONObject().put("code",code).put("value",2));cmd.put("extCmd",ext)}
                "window"->{val name=mapOf("0" to "window_close","1" to "window_open","2" to "window_vent")[p.optString("controlType")] ?: throw CheryException("unsupported");return control(name,p)}
                "find_car"->{
                    require(p.keys().asSequence().all{it in setOf("controlType")})
                    val mode=p.opt("controlType");require(mode is Number && mode.toDouble()%1.0==0.0)
                    val mapped=mapOf("1" to 0,"2" to 1,"3" to 2)[mode.toString()] ?: throw CheryException("invalidInput")
                    set("FindCar",mapped)
                }
                "sunroof"->{
                    require(p.keys().asSequence().all{it in setOf("controlType","skylightType")})
                    require(p.opt("skylightType")=="0")
                    val mode=p.opt("controlType");require(mode is String)
                    val mapped=mapOf("0" to 1,"1" to 0,"2" to 3)[mode.toString()] ?: throw CheryException("invalidInput")
                    set("SkyWindow",mapped)
                }
                "charge_start_stop_control"->{
                    require(p.keys().asSequence().all{it in setOf("controlType")})
                    val mode=p.opt("controlType");require(mode is String)
                    val mapped=mapOf("0" to 0,"1" to 2)[mode.toString()] ?: throw CheryException("invalidInput")
                    set("CHARGE_TYPE",mapped)
                }
                "steering_wheel_control"->{
                    require(p.keys().asSequence().all{it in setOf("controlType","level")})
                    val mode=p.opt("controlType");require(mode is String)
                    val mapped=mapOf("0" to 2,"1" to 1)[mode.toString()] ?: throw CheryException("invalidInput")
                    set("STEERING_WHEEL_HEATING",mapped)
                    val level=p.opt("level") ?: 0;require(level is Number && level.toDouble().isFinite() && level.toDouble()%1.0==0.0 && level.toDouble() in 0.0..2147483647.0);cmd.put("extCmd",org.json.JSONArray().put(JSONObject().put("code","STEERING_WHEEL_HEATING_TEMPT").put("value",0)).put(JSONObject().put("code","HEATING_GEAR_TEMPT").put("value",level)))
                }
                "seat"->{
                    val heat=mapOf("mSeatHeating" to "LEFTHEAT","pSeatHeating" to "RIGHTHEAT","blSeatHeating" to "BACKLEFTHEAT","bmSeatHeating" to "BACKMIDDLEHEAT","brSeatHeating" to "BACKRIGHTHEAT")
                    val vent=mapOf("mSeatAiry" to "LEFTBLOW","pSeatAiry" to "RIGHTBLOW")
                    val keys=p.keys().asSequence().toList()
                    if(keys.isEmpty()||keys.any{it !in heat && it !in vent})throw CheryException("unsupported")
                    val heating=keys.all{it in heat};if(!heating&&!keys.all{it in vent})throw CheryException("unsupported")
                    keys.forEach{val level=p.opt(it);require(level is String&&Regex("[0-3]").matches(level))}
                    if(heating&&heat.keys.all{p.optString(it)=="0"})set("SEAT_HEATING",2)
                    else {set(if(heating)"SEAT_HEATING" else "SEAT_VEN",1);val ext=org.json.JSONArray();for((source,target) in if(heating)heat else vent)if(p.has(source)){val value=p.getString(source).toInt();ext.put(JSONObject().put("code",target).put("value",if(value==0)8 else value))};cmd.put("extCmd",ext)}
                }
                "air"->{if(p.keys().asSequence().any{it !in setOf("airType","airControlType","temperature","times")} || (p.has("airType") && p.optString("airType")!="0"))throw CheryException("unsupported");val on=p.optString("airControlType");if(on !in listOf("0","1"))throw CheryException("unsupported");set("AutoAirConditioner",on.toInt());if(on=="1"){val t=p.opt("temperature") ?: throw CheryException("protocol");val degrees=t.toString().toDoubleOrNull();if(degrees==null || !degrees.isFinite() || degrees !in 16.0..32.0)throw CheryException("invalidInput");val ext=org.json.JSONArray();for(code in listOf("mainAcTemperature","viceAcTemperature"))ext.put(JSONObject().put("code",code).put("value",degrees));cmd.put("extCmd",ext)}}
                else->throw CheryException("unsupported")
            };return rawBody(cmd)
        }
        fun result(raw: Any?,ticket: CommandTicket): CommandResult {
            val v=raw as? JSONObject ?: throw CheryException("protocol")
            if(v.optString("sendId")!=ticket.seq || (v.has("vin") && v.optString("vin")!=ticket.vin))throw CheryException("protocol")
            val status=v.optString("status");val reason=v.opt("failedReason")
            return CommandResult(when(status){"CMD_SUCCEED","CMD_START_SUCCEED"->"success";"CMD_PROCESSING"->"pending";else->"failed"},status,if(reason==null||reason==JSONObject.NULL)org.json.JSONArray() else org.json.JSONArray().put(reason),v.optString("failedReason"))
        }

        fun state(raw: Any?,vin: String): JSONObject {val value=raw as? JSONObject ?: throw CheryException("protocol");if(value.opt("vin")!=vin)throw CheryException("protocol");val out=JSONObject(value.toString());for((old,new) in listOf("latitude" to "lat","longitude" to "lon","soc" to "electricitySurplus","electricEnduranceMileage" to "electricitymileage")){if(out.has(old)){out.put(new,out.get(old));if(old in listOf("latitude","longitude"))out.remove(old)}};if(out.has("doorLock"))out.put("stspRawDoorLock",value.get("doorLock")).put("doorLock",when(value.optString("doorLock")){"1"->"0";"2"->"1";else->"0xFFFF"});if(out.has("trunkDoor"))out.put("stspRawTrunkDoor",value.get("trunkDoor")).put("trunkDoor",when(value.optString("trunkDoor")){"2"->"0";"1"->"1";else->"0xFFFF"});return out}
    }
}
