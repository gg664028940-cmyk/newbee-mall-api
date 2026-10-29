/**
 * 严肃声明：
 * 开源版本请务必保留此注释头信息，若删除我方将保留所有法律责任追究！
 * 本软件已申请软件著作权，受国家版权局知识产权以及国家计算机软件著作权保护！
 * 可正常分享和学习源码，不得用于违法犯罪活动，违者必究！
 * Copyright (c) 2019-2021 十三 all rights reserved.
 * 版权所有，侵权必究！
 */
package ltd.newbee.mall.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.parameters.Parameter;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * springdoc（OpenAPI 3）文档配置。
 * 迁移自 springfox Docket（Boot 3 下 springfox 已不可用，见 feat/boot3-jdk17-upgrade 分支）。
 * 对应关系：
 *   Docket 组扫描            -> GroupedOpenApi.packagesToScan
 *   Docket.globalRequestParameters -> OpenApiCustomiser 为每个 operation 追加 header 参数
 *   ApiInfoBuilder           -> OpenAPI().info(Info)
 */
@Configuration
public class Swagger3Config {

    /**
     * 接口分组：扫描 ltd.newbee.mall.api 包下全部 REST 接口，分组名 v1。
     */
    @Bean
    public GroupedOpenApi mallApi() {
        return GroupedOpenApi.builder()
                .group("v1")
                .packagesToScan("ltd.newbee.mall.api")
                .addOpenApiCustomizer(globalTokenHeaderCustomiser())
                .build();
    }

    /**
     * 等价于原 Docket.globalRequestParameters()：
     * 为每个 operation 的入参追加 header 里的 token（登录认证，非必传）。
     */
    private OpenApiCustomizer globalTokenHeaderCustomiser() {
        return openApi -> addTokenHeaderToAllOperations(openApi);
    }

    /**
     * 全局兜底：让"无分组默认文档"(/v3/api-docs)也带上 token 头，
     * 与分组文档(/v3/api-docs/v1)保持一致（Global 作用于默认文档，Group 作用于分组文档，互不重复）。
     */
    @Bean
    public GlobalOpenApiCustomizer defaultDocTokenHeader() {
        return openApi -> addTokenHeaderToAllOperations(openApi);
    }

    /** 共享逻辑：遍历全部 operation 追加 token header */
    private void addTokenHeaderToAllOperations(OpenAPI openApi) {
        openApi.getPaths().values().stream()
                .flatMap(pathItem -> pathItem.readOperations().stream())
                .forEach(operation -> operation.addParametersItem(
                        new Parameter()
                                .in("header")
                                .name("token")
                                .description("登录认证token")
                                .required(false)));
    }

    /**
     * 等价于原 ApiInfoBuilder()：文档标题、描述与版本。
     */
    @Bean
    public OpenAPI apiInfo() {
        return new OpenAPI().info(new Info()
                .title("新蜂商城接口文档")
                .description("swagger接口文档")
                .version("2.0"));
    }
}
