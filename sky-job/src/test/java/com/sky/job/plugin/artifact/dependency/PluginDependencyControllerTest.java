package com.sky.job.plugin.artifact.dependency;

import com.sky.job.plugin.artifact.PluginArtifactRegistry;
import com.sky.job.plugin.artifact.PluginDefinition;
import com.sky.job.plugin.storage.PluginAuditStore;
import com.sky.job.security.AuthenticatedUser;
import com.sky.job.security.CustomUserDetailsService;
import com.sky.job.security.JwtRequestFilter;
import com.sky.job.security.JwtTokenService;
import com.sky.job.security.PermissionNames;
import com.sky.job.security.RestAccessDeniedHandler;
import com.sky.job.security.RestAuthenticationEntryPoint;
import com.sky.job.security.SecurityConfig;
import com.sky.job.web.ApiResponseAdvice;
import com.sky.job.web.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PluginDependencyController.class)
@Import({PluginDependencyManagementService.class, SecurityConfig.class, JwtRequestFilter.class,
        RestAuthenticationEntryPoint.class, RestAccessDeniedHandler.class,
        ApiResponseAdvice.class, GlobalExceptionHandler.class})
class PluginDependencyControllerTest {
    private static final String URL = "/plugins/definitions/signin-lotter/dependencies";

    @Autowired private MockMvc mvc;
    @MockitoBean private PluginArtifactRegistry registry;
    @MockitoBean private PluginDependencyDeclarationParser parser;
    @MockitoBean private PluginMavenDependencyResolver resolver;
    @MockitoBean private PluginAuditStore auditStore;
    @MockitoBean private JwtTokenService tokens;
    @MockitoBean private CustomUserDetailsService users;

    @ParameterizedTest
    @CsvSource({"node,plugin", "python,plugin", "node,standalone", "python,standalone"})
    void scriptDetailCanReadAnEmptyMavenDependencyList(String engine, String mode) throws Exception {
        when(registry.find("signin-lotter")).thenReturn(Optional.of(definition(engine, mode, "[]")));

        mvc.perform(get(URL).with(user(admin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        verifyNoInteractions(parser, resolver, auditStore);
    }

    @ParameterizedTest
    @CsvSource({"node,plugin", "python,plugin", "node,standalone", "python,standalone"})
    void scriptMavenMutationsStillFailBeforeResolvingOrWriting(String engine, String mode) throws Exception {
        when(registry.find("signin-lotter")).thenReturn(Optional.of(definition(engine, mode, "[]")));

        for (var request : new MockHttpServletRequestBuilder[]{
                post(URL + "/install"), post(URL + "/reinstall"), delete(URL)}) {
            mvc.perform(request.with(user(admin())).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dependencies\":[\"org.example:helper:1.0.0\"]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400001))
                    .andExpect(jsonPath("$.msg").value("Use script environment dependencies for this plugin"));
        }

        verifyNoInteractions(parser, resolver, auditStore);
        verify(registry, never()).updateDependencies(anyString(), anyList());
    }

    @Test
    void javaDetailStillReturnsItsStoredMavenDependencies() throws Exception {
        when(registry.find("signin-lotter")).thenReturn(Optional.of(definition("java", "plugin", """
                [{"groupId":"org.example","artifactId":"helper","version":"1.0.0",
                  "classifier":"","extension":"jar","relativePath":"org/example/helper.jar","sha256":"abc"}]
                """)));

        mvc.perform(get(URL).with(user(admin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].groupId").value("org.example"))
                .andExpect(jsonPath("$.data[0].artifactId").value("helper"))
                .andExpect(jsonPath("$.data[0].version").value("1.0.0"));
    }

    @Test
    void unknownPluginDoesNotBecomeAnEmptySuccessfulResponse() throws Exception {
        when(registry.find("signin-lotter")).thenReturn(Optional.empty());

        mvc.perform(get(URL).with(user(admin())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400001))
                .andExpect(jsonPath("$.msg").value("Plugin definition not found"));
    }

    private PluginDefinition definition(String engine, String mode, String dependencies) {
        return new PluginDefinition("signin-lotter", "1.0.0", "Signin", "", "plugin", "sha256",
                "{}", "{}", "{}", dependencies, "admin", null, null, engine, "main", mode);
    }

    private AuthenticatedUser admin() {
        return new AuthenticatedUser("1", "admin", "", 1L, true, Set.of("ADMIN"),
                Set.of(PermissionNames.PLUGIN_RUNTIME_READ, PermissionNames.PLUGIN_RUNTIME_MANAGE));
    }
}
