package com.kairui.tools.sqlgenerate.support;

/** 采样未完成的结构化原因；JDBC 超时保留为诊断，不承担生成预算控制。 */
public record SamplingIssue(String code, String message) { }
