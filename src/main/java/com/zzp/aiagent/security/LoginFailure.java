package com.zzp.aiagent.security;
public class LoginFailure extends RuntimeException {
    private final int status;
    public LoginFailure(int status) { super(status == 401 ? "未登录或登录已失效" : "身份服务暂不可用"); this.status=status; }
    public int status() { return status; }
    public int code() { return status == 401 ? 40100 : 50200; }
}

