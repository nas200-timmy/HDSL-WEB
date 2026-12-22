rootProject.name = "HDSL-web"

// 托底 Agent（Rescue）：纯 Java 核心子模块，零 Web/面板依赖，编译期独立、
// 运行期由主项目 implementation(project(":rescue")) 合并进同一个 hdsl-web.jar，
// 锁死单实例、生命周期随面板。
include("rescue")
