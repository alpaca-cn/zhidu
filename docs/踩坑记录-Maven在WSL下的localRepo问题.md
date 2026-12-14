# 本机 Maven 全局配置在 WSL 下会失效 —— 必须覆盖

## 问题

`E:\maven\apache-maven-3.9.4-bin\apache-maven-3.9.4\conf\settings.xml` 第 55 行写的是：

```xml
<localRepository>E:\maven\apache-maven-3.9.4-bin\apache-maven-3.9.4\mvn-repo</localRepository>
```

这是 **Windows 路径**。在 WSL 里 Maven 会把它当成一个字面量目录名，
于是在当前工作目录下创建一个叫 `E:\maven\...\mvn-repo` 的**畸形目录**，
依赖全部"下载成功"但实际读不到，编译时报一堆 `package org.springframework.boot does not exist`。

**症状**：`mvn package` 报找不到 Spring 的类，但没有任何网络错误。

## 解决

在 WSL 里执行 Maven 时**显式指定 local repo**：

```bash
mvn -Dmaven.repo.local="$HOME/.m2/repository" spring-boot:run
```

> 注意：必须用**双引号**让 `$HOME` 展开。
> 写成 `-Dmaven.repo.local=~/.m2/repository` 或 `-Dmaven.repo.local=/home/$USER/.m2/repository`
> 在 `wsl -e bash -c "..."` 里都会展开失败，变成 `/home/.m2/repository`。

## 一劳永逸（推荐）

在 `~/.bashrc` 里加别名：

```bash
alias mvnw='mvn -Dmaven.repo.local="$HOME/.m2/repository"'
```

之后全部用 `mvnw` 代替 `mvn`。

或者直接改全局 settings.xml，把路径换成 WSL 路径：

```xml
<localRepository>/home/alpaca/.m2/repository</localRepository>
```

> 但这样 Windows 侧 IDEA 里的 Maven 就用不了同一个仓库了。
> **推荐用别名**，不动全局配置。

## 影响范围

M1 与 M2 都会碰到（两人都在 `backend-java` 里写代码）。M3（Python）不需要管。
