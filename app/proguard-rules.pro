# Keep native method declarations
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Apache Commons Compress
-keep class org.apache.commons.compress.** { *; }

# v1.47.4: R8 缺类豁免（commons-compress 可选依赖 brotli/pack200/asm/slf4j，运行路径不可达）
-dontwarn org.brotli.dec.BrotliInputStream
-dontwarn org.objectweb.asm.AnnotationVisitor
-dontwarn org.objectweb.asm.Attribute
-dontwarn org.objectweb.asm.ClassReader
-dontwarn org.objectweb.asm.ClassVisitor
-dontwarn org.objectweb.asm.FieldVisitor
-dontwarn org.objectweb.asm.Label
-dontwarn org.objectweb.asm.MethodVisitor
-dontwarn org.objectweb.asm.Type
-dontwarn org.slf4j.impl.StaticLoggerBinder

# v1.0 正式版: pgjdbc 的 GSS/Spnego 认证依赖 JDK 类（org.ietf.jgss.*），安卓无此类——
# 运行路径不可达（PG 连接不走 GSS 模式），R8 全图分析需豁免
-dontwarn org.ietf.jgss.**
-dontwarn org.postgresql.gss.**
# Please add these rules to your existing keep rules in order to suppress warnings.
# This is generated automatically by the Android Gradle plugin.
-dontwarn edu.umd.cs.findbugs.annotations.SuppressFBWarnings
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.MemoryMXBean
-dontwarn java.lang.management.MemoryUsage
-dontwarn javax.naming.InvalidNameException
-dontwarn javax.naming.ldap.LdapName
-dontwarn javax.naming.ldap.Rdn
-dontwarn javax.security.sasl.SaslException
-dontwarn javax.xml.stream.XMLInputFactory
-dontwarn javax.xml.stream.XMLOutputFactory
-dontwarn javax.xml.stream.XMLStreamException
-dontwarn javax.xml.stream.XMLStreamReader
-dontwarn javax.xml.stream.XMLStreamWriter
-dontwarn javax.xml.transform.stax.StAXResult
-dontwarn javax.xml.transform.stax.StAXSource