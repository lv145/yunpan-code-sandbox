package com.lgg.yunpancodesandbox.utils;

import cn.hutool.core.util.StrUtil;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.*;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.*;
import com.github.dockerjava.core.command.LogContainerResultCallback;
import com.lgg.yunpancodesandbox.common.ErrorCode;
import com.lgg.yunpancodesandbox.docker.DockerCmdResultCallback;
import com.lgg.yunpancodesandbox.docker.DockerFlagManager;
import com.lgg.yunpancodesandbox.exception.BusinessException;
import com.lgg.yunpancodesandbox.model.ExecuteCmdInfo;
import com.lgg.yunpancodesandbox.model.enums.LanguageEnum;
import com.lgg.yunpancodesandbox.model.enums.SandBoxResponseStatus;
import com.lgg.yunpancodesandbox.model.enums.SandboxExceptionMsgEnum;
import com.lgg.yunpancodesandbox.sandbox.CodeSandboxProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StopWatch;

import java.io.ByteArrayInputStream;
import java.io.Closeable;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * @author Dragon
 */
@Slf4j
public class DockerUtils {
    public static final String DOCKER_STATE_RUNNING = "running";
    public static final String LANGUAGE_CONTAINER_COMPILE_SUFFIX = "compile-";
    /** 读取 Docker stats，返回容器运行期间的内存峰值，单位字节 */
    public static long getContainerMaxMemory(DockerClient dockerClient, String containerId) throws InterruptedException {
        AtomicLong peakMemory = new AtomicLong(0L);
        CountDownLatch latch = new CountDownLatch(1);
        // 保存closeable用来关闭stats流
        AtomicReference<Closeable> statsCloseable = new AtomicReference<>();

        ResultCallback<Statistics> statsCallback = new ResultCallback<Statistics>() {
            @Override
            public void onStart(Closeable closeable) {
                statsCloseable.set(closeable);
            }

            @Override
            public void onNext(Statistics stats) {
                if (stats.getMemoryStats() != null && stats.getMemoryStats().getMaxUsage() != null) {
                    peakMemory.updateAndGet(v -> Math.max(v, stats.getMemoryStats().getMaxUsage()));
                    // 收到第一条有效数据，放行
                    latch.countDown();
                }
            }
            @Override
            public void onError(Throwable throwable) {
                log.warn("读取容器内存统计失败，containerId={}, reason={}", containerId, throwable.getMessage());
                latch.countDown();
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }

            @Override
            public void close() {
            }
        };

        dockerClient.statsCmd(containerId)
                .withNoStream(false) // 持续流式
                .exec(statsCallback);

        // 最多等待2s拿到第一条stats，不要无限等
        latch.await(2, TimeUnit.SECONDS);

        return peakMemory.get();
    }

    /**
     * 在容器中执行命令，同时采集标准输出、错误输出、耗时和内存峰值。
     */
    public static ExecuteCmdInfo executeDockerCmd(DockerClient dockerClient,String[] cmdArray,
                                                  String containerId, CodeSandboxProperties properties,String inputText) {

        AtomicBoolean outputLimitExceeded = new AtomicBoolean(false);
        StringBuilder resultBuilder = new StringBuilder();
        StringBuilder errorBuilder = new StringBuilder();
        ExecCreateCmdResponse execResponse = dockerClient.execCreateCmd(containerId)
                .withCmd(cmdArray).withAttachStderr(true).withAttachStdin(true)
                .withAttachStdout(true).exec();
        //创建回调
        DockerCmdResultCallback callback=new DockerCmdResultCallback(resultBuilder,errorBuilder,
                properties.getMaxOutputLength(),outputLimitExceeded);


        long time;
        StopWatch stopWatch = new StopWatch();
        boolean isCompleted;
        long memory;

        try {
            ExecStartCmd execStartCmd = dockerClient.execStartCmd(execResponse.getId());
            if (StrUtil.isNotBlank(inputText)) {
                String formatInputText = StdinNormalizeUtil.formattingParameter(inputText);
                execStartCmd.withStdIn(new ByteArrayInputStream(formatInputText.getBytes(StandardCharsets.UTF_8)));
            }
            stopWatch.start();

            isCompleted = execStartCmd.exec(callback)
                    .awaitCompletion(properties.getTimeOut(), TimeUnit.MILLISECONDS);
            stopWatch.stop();
            memory = getContainerMaxMemory(dockerClient, containerId);
        } catch (InterruptedException e) {
            stopWatch.stop();
            Thread.currentThread().interrupt();
            throw new BusinessException(com.lgg.yunpancodesandbox.common.ErrorCode.SYSTEM_ERROR,
                    SandboxExceptionMsgEnum.DOCKER_ERROR.getMessage());
        }
        Long exitCode = dockerClient.inspectExecCmd(execResponse.getId()).exec().getExitCodeLong();
        time = stopWatch.getLastTaskTimeMillis();
        // 取出完整内容
        String resultMessage = resultBuilder.toString().replaceAll("[\\r\\n]+$", "");
        String errorMessage = errorBuilder.toString();

        ExecuteCmdInfo executeCmdInfo = ExecuteCmdInfo.builder().errorMessage(errorMessage)
                .exitValue(exitCode == null ? null : exitCode.intValue())
                .resultMessage(resultMessage).memory(memory/1024) //kb
                .time(time).status(SandBoxResponseStatus.SUCCESS).build();

        if (StrUtil.isNotBlank(errorMessage)){
            log.info("运行出现错误:{}", errorMessage);
            // 修剪末尾换行
            executeCmdInfo.setErrorMessage(errorMessage);
            executeCmdInfo.setStatus(SandBoxResponseStatus.RUN_FAILED);
            return executeCmdInfo;
        }

        if (outputLimitExceeded.get()) {
            log.info("执行用例输出超限，限制长度：{}" , properties.getMaxOutputLength() );
            // 修剪末尾换行
            SandBoxResponseStatus status = SandBoxResponseStatus.OUTPUT_LIMIT_EXCEEDED;
            executeCmdInfo.setErrorMessage(status.getMessage());
            executeCmdInfo.setStatus(status);
            return executeCmdInfo;
        }
        if (!isCompleted) {
            log.info("执行用例超时，限制时间：{}" , properties.getTimeOut() +"ms");
            SandBoxResponseStatus runTimeOut =SandBoxResponseStatus.RUN_TIME_OUT ;
            executeCmdInfo.setErrorMessage(runTimeOut.getMessage());
            executeCmdInfo.setStatus(runTimeOut);
            return executeCmdInfo;
        }
        return executeCmdInfo;
    }

    /**
     * 根据 image:tag 查询正在运行的容器
     * @param dockerClient docker客户端
     * @param imageWithTag 例如 openjdk:8-alpine
     * @return 找到返回Container，没找到返回null（只找running的）
     */
    public static Container findRunningContainerIdByAncestor(DockerClient dockerClient, String imageWithTag) {
        List<Container> list = dockerClient.listContainersCmd()
                .withShowAll(true) // false：只看running
                .withNameFilter(Collections.singletonList(imageWithTag))
                .exec();
        String expectedName = "/" + imageWithTag;
        return list.stream()
                .filter(container -> container.getNames() != null
                        && Arrays.stream(container.getNames()).anyMatch(expectedName::equals))
                .findFirst()
                .orElse(null);
    }

    /** 创建受限容器：限制内存和 CPU、关闭网络。 */
    public static synchronized String createContainer(DockerClient dockerClient,String imageName, String userCodeParentPath,
                                         String globalDockerCodeDirName ,Boolean isCompile) {
         Map<String, String>  logOpts = new HashMap<>();
        logOpts.put("max-size", "2m");
        logOpts.put("max-file", "1");
        LogConfig logConfig = new LogConfig(LogConfig.LoggingType.JSON_FILE, logOpts);
        HostConfig hostConfig = new HostConfig()
                .withRestartPolicy(RestartPolicy.onFailureRestart(3))
                .withMemory(100 * 1000 * 1000L)
                .withMemorySwap(100 * 1000 * 1000L)
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(Collections.singletonList("no-new-privileges:true"))
                .withReadonlyRootfs(true)
                .withPidsLimit(32L)
                .withTmpFs(Collections.singletonMap("/tmp", "size=32m,nosuid,nodev"))
                .withCpuCount(1L)
                .withNanoCPUs(1_000_000_000L)
                .withLogConfig(logConfig)
                .withBinds(new Bind(userCodeParentPath, new Volume(globalDockerCodeDirName),AccessMode.rw));
        CreateContainerCmd cmd = dockerClient
                .createContainerCmd(imageName)
                .withUser("1000:1000")
                .withHostConfig(hostConfig)
                .withNetworkDisabled(true)
                .withAttachStderr(true);

        if (isCompile){
            // 覆盖镜像自带的 ENTRYPOINT，确保 sleep 真正作为容器主进程运行。
            cmd.withEntrypoint("sh", "-c").withCmd("sleep 864000");
            String containerName=LANGUAGE_CONTAINER_COMPILE_SUFFIX+ LanguageEnum.getLanguageByImageName(imageName);
            cmd.withName(containerName);
            Container container = findRunningContainerIdByAncestor(dockerClient, containerName);
            String existingImage = container == null ? null : dockerClient.inspectContainerCmd(container.getId())
                    .exec().getConfig().getImage();
            if (container != null
                    && DOCKER_STATE_RUNNING.equalsIgnoreCase(container.getState())
                    && imageName.equals(existingImage)) {
                return container.getId();
            }
            // 停止态或旧镜像创建的容器都按当前镜像配置重新创建。
            if (container != null) {
                dockerClient.removeContainerCmd(container.getId()).withForce(true).exec();
            }
            CreateContainerResponse response = cmd.exec();
            dockerClient.startContainerCmd(response.getId()).exec();
            return response.getId();
        }

        // exec 中运行用户程序；容器保持存活且不受镜像 ENTRYPOINT 影响。
        cmd.withAttachStdout(true).withEntrypoint("sh", "-c").withCmd("sleep 30000");
        CreateContainerResponse response = cmd.exec();
        dockerClient.startContainerCmd(response.getId()).exec();
        return response.getId();
    }
//
//    /** 容器启动命令成功返回后，再通过 inspect 确认主进程仍在运行。 */
//    private static void ensureContainerRunning(DockerClient dockerClient, String containerId) {
//        com.github.dockerjava.api.command.InspectContainerResponse response =
//                dockerClient.inspectContainerCmd(containerId).exec();
//        com.github.dockerjava.api.command.InspectContainerResponse.ContainerState state = response.getState();
//        if (state == null || !Boolean.TRUE.equals(state.getRunning())) {
//            String status = state == null ? "unknown" : state.getStatus();
//            String error = state == null ? "" : state.getError();
//            String logs = getContainerLogs(dockerClient, containerId);
//            String message = String.format("Docker 容器启动后立即退出，containerId=%s, status=%s, exitCode=%s, oomKilled=%s, error=%s, path=%s, args=%s, logs=%s",
//                    containerId, status, state == null ? null : state.getExitCode(),
//                    state == null ? null : state.getOOMKilled(), error,
//                    response.getPath(), Arrays.toString(response.getArgs()), logs);
//            log.error(message);
//            throw new IllegalStateException(message);
//        }
//    }
//    /** 获取已退出容器的标准输出和错误输出，辅助定位启动失败原因。 */
//    private static String getContainerLogs(DockerClient dockerClient, String containerId) {
//        StringBuilder logs = new StringBuilder();
//        try {
//            dockerClient.logContainerCmd(containerId)
//                    .withStdOut(true)
//                    .withStdErr(true)
//                    .withFollowStream(false)
//                    .withTail(100)
//                    .exec(new LogContainerResultCallback() {
//                        @Override
//                        public void onNext(Frame frame) {
//                            logs.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
//                            super.onNext(frame);
//                        }
//                    }).awaitCompletion(2, TimeUnit.SECONDS);
//        } catch (Exception e) {
//            log.warn("读取容器日志失败，containerId={}, reason={}", containerId, e.getMessage());
//        }
//        return logs.toString().replaceAll("[\\r\\n]+$", "");
//    }
    /** 无论程序成功、失败还是超时，都必须清理容器。 */
    public static void closeContainer(DockerClient dockerClient, String containerId) {
        if (containerId == null) {
            return;
        }
        try {
            dockerClient.killContainerCmd(containerId).exec();
        } catch (NotModifiedException ignored) {
        } catch (Exception e) {
            log.warn("关闭容器失败: {}", e.getMessage());
        }
        try {
            dockerClient.removeContainerCmd(containerId).exec();
        } catch (Exception e) {
            log.warn("删除容器失败: {}", e.getMessage());
        }
    }

    //将已存在镜像状态设置未true;
    public static void checkImagesExists(DockerClient dockerClient, DockerFlagManager dockerFlagManager) {
        List<Image> images = dockerClient.listImagesCmd().withShowAll(true).exec();

        for (LanguageEnum value : LanguageEnum.values()) {
            String imageName = value.getImageName();
            images.forEach(image -> {
                String[] repoTags = image.getRepoTags();
                if(repoTags != null){
                    Arrays.stream(repoTags).forEach(tag -> {
                        if (imageName.equals(tag)) {
                            dockerFlagManager.markSuccess(imageName);
                        }
                    });
                }
            });
        }
    }
}
