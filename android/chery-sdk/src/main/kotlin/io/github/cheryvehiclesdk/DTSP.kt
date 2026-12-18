package io.github.cheryvehiclesdk
import org.json.JSONObject
import org.json.JSONArray
import java.security.MessageDigest
import java.util.Base64

/** Independent platform=1 adapter. Values are shipped app protocol configuration, not account credentials. */
internal object DTSP {
    const val host="https://cloudrivechery.mychery.com:443"
    const val appId="356309228802482809"
    const val secret="Zm4LAgCQ1ArUG0lJD1RGxDSj1Q4x3ZiRYUaxgCypOCtt4dV48ruIgXJfZQSi3AKk"
    fun envelope(body: JSONObject,requestId: String): JSONObject {
        val v=JSONObject().put("appId",appId).put("data",body.toString()).put("requestId",requestId).put("version","0100")
        val text=v.keys().asSequence().sorted().joinToString("") { "$it=${v.getString(it)}&" }+"secretKey=$secret"
        return v.put("sign",Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))).uppercase(java.util.Locale.ROOT))
    }
    fun translate(action: String,p: JSONObject): Pair<String,JSONObject> {
        val b=JSONObject();val allowed: Set<String>;val suffix: String
        fun integer(key: String): String { val v=p.get(key); val s=v.toString(); require(Regex("-?[0-9]+").matches(s)); return s.toLong().toString() }
        when {
            action in listOf("lock","unlock") -> { allowed=setOf("lockType");suffix="doorState";b.put("doorState",p.getString("lockType")) }
            action=="engine" || action.startsWith("engine_") -> {allowed=setOf("controlType","times");suffix="engineState";b.put("engineState",p.getString("controlType"));if(p.has("times")) b.put("engineTime",p.getInt("times"))}
            action=="window" || action.startsWith("window_") -> {if(!p.has("controlType")) throw CheryException("unsupported");allowed=setOf("controlType");suffix="windowState";b.put("windowState",mapOf("0" to "0","1" to "3","2" to "1","3" to "2")[p.getString("controlType")] ?: throw CheryException("unsupported"))}
            action=="tailgate" || action.startsWith("tailgate_") -> {allowed=setOf("controlType");suffix="liftgateOperateState";b.put("liftgateOperateState",p.getString("controlType"))}
            action=="find_car" -> {allowed=setOf("controlType");suffix="findCar";if(p.optString("controlType")!="3") throw CheryException("unsupported")}
            action=="seat" -> {
                val fields=mapOf("mSeatHeating" to "dSeatHeatingState","pSeatHeating" to "pSeatHeatingState","mSeatAiry" to "dSeatVentilateState","pSeatAiry" to "pSeatVentilateState","blSeatHeating" to "lSeatHeatingState2","brSeatHeating" to "rSeatHeatingState2","bmSeatHeating" to "mSeatHeatingState2","blSeatAiry" to "lSeatVentilateState2","brSeatAiry" to "rSeatVentilateState2","bmSeatAiry" to "mSeatVentilateState2","times" to "airTime")
                allowed=fields.keys;suffix="airState"
                if(!p.keys().asSequence().any{it!="times"})throw CheryException("unsupported")
                p.keys().forEach{k->val target=fields[k] ?: throw CheryException("unsupported");b.put(target,integer(k))}
            }
            action=="air" -> {
                val fields=mapOf("airType" to "airType","airControlType" to "airState","temperature" to "airTemperature","times" to "airTime","airPurControlType" to "airPurification","frontDefrosting" to "fWinHeatingState","backDefrosting" to "rWinHeatingState","mSeatHeating" to "dSeatHeatingState","pSeatHeating" to "pSeatHeatingState","mSeatAiry" to "dSeatVentilateState","pSeatAiry" to "pSeatVentilateState","blSeatHeating" to "lSeatHeatingState2","brSeatHeating" to "rSeatHeatingState2","bmSeatHeating" to "mSeatHeatingState2","blSeatAiry" to "lSeatVentilateState2","brSeatAiry" to "rSeatVentilateState2","bmSeatAiry" to "mSeatVentilateState2")
                allowed=fields.keys;suffix="airState";p.keys().forEach { k->val target=fields[k] ?: throw CheryException("unsupported");b.put(target,if(k=="temperature") p.getString(k) else if(k in listOf("airType","airControlType")) integer(k).toInt() else integer(k)) }
            }
            else -> throw CheryException("unsupported")
        }
        if(p.keys().asSequence().any { it !in allowed }) throw CheryException("unsupported")
        return Pair("/cheryAppControl/vehicleRemoteControl/vehicleCommand/$suffix",b)
    }
    fun receipt(body: Any?,t: CommandTicket): CommandResult {
        val b=body as? JSONObject ?: return CommandResult("pending")
        if(t.seq.isEmpty() || b.optString("seq")!=t.seq || b.optString("vin")!=t.vin) return CommandResult("pending")
        val value=b.opt("result"); val r=value?.toString() ?: return CommandResult("pending")
        if(!Regex("-?[0-9]+").matches(r) || r.toLongOrNull()==null) return CommandResult("pending")
        val message=b.opt("codeMsg") as? String ?: ""
        if(r.toLongOrNull()==0L) return CommandResult(if(b.optString("asyncLater")=="1" || b.optString("num")=="0") "intermediate" else "success",r,message=message)
        return CommandResult("failed",r,b.optJSONArray("codeList") ?: JSONArray(),message)
    }
}
