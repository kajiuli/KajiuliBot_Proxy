plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":common-Bot"))
    api("org.yaml:snakeyaml:1.33")
    // YamlTextPatch 复用与 Spigot 端一致的 JSON 序列化方式写回配置值。
    implementation("com.alibaba:fastjson:2.0.66")
}

kotlin {
    jvmToolchain(8)
}
