package com.pigpress.core.format.pigchat;

/** 单条消息。type: 0=文本 1=图片 2=语音 3=视频 4=拍一拍(content="0"拍自己/"1"拍对方,后缀取资料) 5=时间标记(content=自定义时间文本,可空)；content=文本或媒体路径。 */
public class Msg {
    public static final int TYPE_TEXT = 0, TYPE_IMAGE = 1, TYPE_AUDIO = 2, TYPE_VIDEO = 3, TYPE_PAT = 4, TYPE_TIME = 5;
    public boolean fromMe;
    public int type;
    public long timestamp;   // 毫秒
    public String content;

    public Msg() {}
    public Msg(boolean fromMe, int type, long timestamp, String content) {
        this.fromMe = fromMe; this.type = type; this.timestamp = timestamp; this.content = content;
    }
    public String typeStr() {
        switch (type) {
            case TYPE_IMAGE: return "image";
            case TYPE_AUDIO: return "voice";
            case TYPE_VIDEO: return "video";
            case TYPE_PAT: return "拍一拍";
            case TYPE_TIME: return "时间";
            default: return "text";
        }
    }
}
