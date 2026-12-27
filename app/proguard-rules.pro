# kotlinx.serialization 用属性名当 JSON 键，模型类字段名一旦被混淆，store.json 就读不回来
-keep class com.newmanhua.app.model.** { *; }
-keep class com.newmanhua.app.worker.TaskRecord { *; }

# 序列化器、注解与泛型签名：R8 默认会裁掉，裁掉后 serializer 反射查不到
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations, AnnotationDefault, EnclosingMethod
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
