package io.github.cheryvehiclesdk
import org.json.JSONObject
import org.json.JSONArray
/** Pure evidence adapter. No HTTP, device registration or control side effects. */
object CheryFeatures {
 private const val SPEC="{\"sunroof\":{\"remote\":[\"209\"],\"stsp_remote\":[\"00714\"],\"ble\":[\"1130\"],\"remote_actions\":{\"open\":\"20901\",\"vent\":\"20902\",\"close\":\"20903\"},\"ble_actions\":{\"open\":\"113001\",\"vent\":\"113002\",\"close\":\"113003\"},\"sdk_platforms\":[\"0\",\"2\"]},\"electric_tailgate\":{\"remote\":[\"207\"],\"stsp_remote\":[\"00717\"],\"ble\":[\"1127\"],\"remote_actions\":{\"open\":\"20701\",\"close\":\"20702\"},\"ble_actions\":{},\"sdk_platforms\":[\"0\",\"1\",\"2\"]},\"trunk_unlock\":{\"remote\":[\"20502\"],\"stsp_remote\":[],\"ble\":[\"100902\"],\"remote_actions\":{},\"ble_actions\":{},\"sdk_platforms\":[]}}"
 private fun code(v:Any?):String? {if(v is String)return v.takeIf{it.matches(Regex("[0-9]+"))};if(v is Number){val d=v.toDouble();if(d.isFinite()&&d>=0&&d<=9007199254740991.0&&d%1==0.0)return String.format(java.util.Locale.ROOT,"%.0f",if(d==0.0)0.0 else d)};return null}
 private fun presence(v:Any?,max:Int=256):Boolean? {if(v !is String||v.toByteArray(Charsets.UTF_8).size>max||v.any{it.code<32||it.code==127})return null;return v.trim().isNotEmpty()&&v.trim()!="0"}
 private fun either(a:Boolean?,b:Boolean?):Boolean? = if(a==true||b==true)true else if(a==false&&b==false)false else null
 fun profile(vehicle:JSONObject,permissions:Any?=null):JSONObject {
  val spec=JSONObject(SPEC);val p=code(vehicle.opt("platform")).takeIf{it in listOf("0","1","2")};val stsp=p=="2";val rows=if(stsp)(permissions as? JSONObject)?.opt("funs") as? JSONArray else permissions as? JSONArray
  var valid=p!=null&&rows!=null&&rows.length() in 1..4096;val ids=mutableSetOf<String>()
  if(valid)for(i in 0 until rows!!.length()){val row=rows.opt(i) as? JSONObject;val c=if(stsp)(row?.opt("cmdCode") as? String)?.takeIf{it.matches(Regex("[A-Za-z0-9]+"))} else code(row?.opt("id"));if(c==null||!ids.add(c)){valid=false;break}}
  fun codes(a:JSONArray):List<String> = (0 until a.length()).map{a.getString(it)}
  fun listed(a:List<String>,available:Boolean=true):Boolean? = if(valid&&available&&a.isNotEmpty())a.any{it in ids} else null
  val features=JSONObject()
  for(name in spec.keys()){val s=spec.getJSONObject(name);val rc=codes(s.getJSONArray(if(stsp)"stsp_remote" else "remote"));val bc=if(stsp)emptyList() else codes(s.getJSONArray("ble"));val remote=listed(rc);val ble=listed(bc,!stsp);val ra=JSONObject();val ba=JSONObject();for(k in s.getJSONObject("remote_actions").keys())ra.put(k,listed(listOf(s.getJSONObject("remote_actions").getString(k)),!stsp)?:JSONObject.NULL);for(k in s.getJSONObject("ble_actions").keys())ba.put(k,listed(listOf(s.getJSONObject("ble_actions").getString(k)),!stsp)?:JSONObject.NULL)
   features.put(name,JSONObject().put("remote_permission_codes",JSONArray(rc)).put("ble_permission_codes",JSONArray(bc)).put("remote_listed",remote?:JSONObject.NULL).put("ble_listed",ble?:JSONObject.NULL).put("any_channel_listed",either(remote,ble)?:JSONObject.NULL).put("remote_actions",ra).put("ble_actions",ba).put("remote_sdk_supported",p?.let{it in codes(s.getJSONArray("sdk_platforms"))}?:JSONObject.NULL).put("ble_sdk_supported",false).put("hardware",JSONObject.NULL).put("executable",JSONObject.NULL))}
  val kind=code(vehicle.opt("sunroofType"));val dk=code(vehicle.opt("dkType"));val address=presence(vehicle.opt("bleMac"));val version=code(vehicle.opt("dkVersion"))
  val bluetooth=JSONObject().put("dk_type",dk?:JSONObject.NULL).put("dk_version",version?:JSONObject.NULL).put("address_present",address?:JSONObject.NULL).put("host_present",presence(vehicle.opt("hostName"))?:JSONObject.NULL).put("configuration_present",either(dk?.let{it!="0"},address)?:JSONObject.NULL).put("hardware",JSONObject.NULL).put("account_authorized",JSONObject.NULL).put("device_registered",JSONObject.NULL).put("key_active",JSONObject.NULL).put("protocol_lookup_ready",false)
  return JSONObject().put("schema_version",1).put("platform",p?:JSONObject.NULL).put("permission_source",if(valid)if(stsp)"stsp_funs" else "id_list" else "unknown").put("permissions_valid",valid).put("features",features).put("vehicle_configuration",JSONObject().put("sunroof_type",kind?:JSONObject.NULL).put("sunroof_kind",when(kind){"1"->"panoramic";"0"->"electric";else->"unknown"}).put("bluetooth_key",bluetooth))
 }
}
