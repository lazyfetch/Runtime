package com.runtime.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.util.ClassUtils;

@Configuration(proxyBeanMethods = false)
@ImportRuntimeHints(NativeHints.Registrar.class)
public class NativeHints {

    static class Registrar implements RuntimeHintsRegistrar {

        private static final String[] REFLECTIVE_PACKAGES = { "io/jsonwebtoken/impl", "io/jsonwebtoken/jackson" };
        private static final String[] JSON_PACKAGES = { "com/runtime/model" };

        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            for (String pkg : REFLECTIVE_PACKAGES) {
                for (String name : classesIn(pkg, classLoader)) {
                    hints.reflection().registerType(TypeReference.of(name),
                            MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                            MemberCategory.INVOKE_PUBLIC_METHODS,
                            MemberCategory.ACCESS_DECLARED_FIELDS);
                }
            }
            BindingReflectionHintsRegistrar binding = new BindingReflectionHintsRegistrar();
            for (String pkg : JSON_PACKAGES) {
                for (String name : classesIn(pkg, classLoader)) {
                    binding.registerReflectionHints(hints.reflection(), ClassUtils.resolveClassName(name, classLoader));
                }
            }
        }

        private static List<String> classesIn(String pkg, ClassLoader classLoader) {
            List<String> names = new ArrayList<>();
            try {
                Resource[] resources = new PathMatchingResourcePatternResolver(classLoader)
                        .getResources("classpath*:" + pkg + "/**/*.class");
                for (Resource r : resources) {
                    String path = r.getURL().toString();
                    String name = path.substring(path.indexOf(pkg), path.length() - 6).replace('/', '.');
                    if (!name.endsWith("package-info") && !name.endsWith("module-info")) {
                        names.add(name);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return names;
        }
    }
}
