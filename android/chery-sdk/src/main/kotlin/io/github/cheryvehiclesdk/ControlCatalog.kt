package io.github.cheryvehiclesdk
import org.json.JSONObject
import org.json.JSONArray

object ControlCatalog {
    private val definitions=JSONObject(controlCatalogData).getJSONObject("controls")
    fun all(): JSONObject = JSONObject(definitions.toString())
    internal val paths: Map<String,String> get() = definitions.keys().asSequence().associateWith { definitions.getJSONObject(it).getString("path") }
    fun validated(action: String,params: JSONObject): JSONObject = prepare(action,params)
    internal fun prepare(action: String,params: JSONObject): JSONObject {
        val spec=definitions.optJSONObject(action) ?: throw CheryException("unsupported")
        val out=JSONObject(params.toString()); val constants=spec.getJSONObject("constants")
        constants.keys().forEach { k->require(!out.has(k) || out.get(k)==constants.get(k)) { "Fixed protocol field cannot be overridden" };out.put(k,constants.get(k)) }
        val branches=spec.optJSONObject("branches")
        branches?.keys()?.forEach { trigger->if(out.has(trigger) && !out.isNull(trigger)) { val allowed=branches.getJSONArray(trigger);require(out.keys().asSequence().all { k->out.isNull(k)||(0 until allowed.length()).any { allowed.getString(it)==k } }) { "Incompatible control parameter branches" } } }
        val normalized=normalizeObject(out,spec.getJSONObject("fields"))
        if(action=="seat") {
            require(normalized.keys().asSequence().any{it!="times"}) { "At least one seat field is required" }
            normalized.keys().forEach{k->if(k=="times") require(normalized.getLong(k)>0) else {val v=normalized.getString(k);require(Regex("[0-9]").matches(v)&&v.toInt() in 0..(if(k.startsWith("thr"))4 else 3)) { "Invalid seat level" }}}
        }
        return normalized
    }
    private fun normalizeObject(input: JSONObject,fields: JSONObject): JSONObject {
        require(input.keys().asSequence().all { fields.has(it) }) { "Unknown or reserved control field" }
        val out=JSONObject()
        fields.keys().forEach { k->
            val f=fields.getJSONObject(k);var v=input.opt(k)
            if(v==null || v==JSONObject.NULL) v=f.opt("default")
            if(v==null || v==JSONObject.NULL) { require(!f.getBoolean("required")) { "Missing control field: $k" } }
            else out.put(k,normalizeValue(v,f))
        }
        return out
    }
    private fun normalizeValue(input: Any,field: JSONObject): Any {
        val enums=field.optJSONArray("enum");if(enums!=null) require((0 until enums.length()).any { enums.getString(it)==input.toString() }) { "Invalid control enum" }
        return when(field.getString("type")) {
            "string" -> { require(input is String);input }
            "integer" -> { require(input is Int || input is Long);input }
            "object" -> { require(input is JSONObject);normalizeObject(input,field.getJSONObject("fields")) }
            "array" -> { require(input is JSONArray); val items=field.optJSONObject("items");if(items==null) input else JSONArray().also { out->(0 until input.length()).forEach { out.put(normalizeValue(input.get(it),items)) } } }
            else -> throw IllegalArgumentException("Unknown schema type")
        }
    }
}
