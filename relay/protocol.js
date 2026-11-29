// 中继协议常量与连接身份解析（Worker 与测试共用）
//
// v13 协议版本 2：支持 role + channel 双通道身份与 /capabilities 能力声明。
// 客户端必须拿到 dualChannel=true 且 protocolVersion>=2 才允许建立控制连接；
// 旧 Worker 没有能力端点，客户端继续保持纯 legacy 模式。

export const PROTOCOL_VERSION = 2;

export const CAPABILITIES = {
  dualChannel: true,
  channels: ["legacy", "control"]
};

/** 连接角色：host（被帮助方） / guest（协助方）。默认 guest，兼容旧连接。 */
export function roleOf(ws) {
  try {
    const meta = ws.deserializeAttachment();
    return meta && meta.role === "host" ? "host" : "guest";
  } catch (e) {
    return "guest";
  }
}

/** 连接通道：control / legacy。没有该字段的旧连接一律按 legacy 处理。 */
export function channelOf(ws) {
  try {
    const meta = ws.deserializeAttachment();
    return meta && meta.channel === "control" ? "control" : "legacy";
  } catch (e) {
    return "legacy";
  }
}
