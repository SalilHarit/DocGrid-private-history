package com.codeforgelabs.docgrid;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import jakarta.persistence.Entity;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

@AnalyzeClasses(
        packages = "com.codeforgelabs.docgrid",
        importOptions = ImportOption.DoNotIncludeTests.class)
class ModuleArchitectureTests {

    @ArchTest
    static final ArchRule AR_01_MODULES_ACYCLIC =
            slices()
                    .matching("com.codeforgelabs.docgrid.(*)..")
                    .should().beFreeOfCycles();

    @ArchTest
    static final ArchRule AR_02_API_NO_PERSISTENCE =
            noClasses()
                    .that().resideInAPackage("..api..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "..persistence..",
                            "..infrastructure..",
                            "org.springframework.jdbc..",
                            "java.sql..",
                            "jakarta.persistence..");

    @ArchTest
    static final ArchRule AR_03_API_NO_ENTITIES =
            noClasses()
                    .that().resideInAPackage("..api..")
                    .should().dependOnClassesThat()
                    .areAnnotatedWith(Entity.class);

    @ArchTest
    static final ArchRule AR_04_STORAGE_INDEPENDENT =
            noClasses()
                    .that().resideInAPackage("..docgrid.storage..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "..docgrid.document..",
                            "..docgrid.job..");

    @ArchTest
    static final ArchRule AR_05_PROCESSING_INDEPENDENT =
            noClasses()
                    .that().resideInAPackage("..docgrid.processing..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "..docgrid.document..",
                            "..docgrid.job..");

    @ArchTest
    static final ArchRule AR_06_IDENTITY_INDEPENDENT =
            noClasses()
                    .that().resideInAPackage("..docgrid.identity..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "..docgrid.document..",
                            "..docgrid.job..",
                            "..docgrid.storage..",
                            "..docgrid.processing..");

    @ArchTest
    static final ArchRule AR_07_APPLICATION_NO_API =
            noClasses()
                    .that().resideInAPackage("..application..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("..api..");

    @ArchTest
    static final ArchRule AR_08_PERSISTENCE_NO_API =
            noClasses()
                    .that().resideInAnyPackage(
                            "..persistence..",
                            "..infrastructure..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("..api..");

    @ArchTest
    static final ArchRule AR_09_APPLICATION_NO_LOCAL_RESULT_STORAGE =
            noClasses()
                    .that().resideInAPackage("..application..")
                    .should().dependOnClassesThat()
                    .haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.storage.LocalJobResultStorage");

    @ArchTest
    static final ArchRule AR_10_DOCUMENT_READ_NO_LOCAL_UPLOAD_STORAGE =
            noClasses()
                    .that().haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.document.application.DocumentReadService")
                    .should().dependOnClassesThat()
                    .haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.storage.LocalUploadStorage");

    @ArchTest
    static final ArchRule AR_11_NO_SPRING_RESOURCE_OUTSIDE_API =
            noClasses()
                    .that().resideInAnyPackage(
                            "..docgrid.storage..",
                            "..docgrid.document.application..",
                            "..docgrid.job.application..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("org.springframework.core.io..");

    @ArchTest
    static final ArchRule AR_12_UPLOAD_NO_LOCAL_STORAGE =
            noClasses()
                    .that().haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.document.application.DocumentUploadService")
                    .should().dependOnClassesThat()
                    .haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.storage.LocalUploadStorage");

    @ArchTest
    static final ArchRule AR_13_APPLICATION_NO_LOCAL_UPLOAD_STORAGE =
            noClasses()
                    .that().resideInAPackage("..application..")
                    .should().dependOnClassesThat()
                    .haveFullyQualifiedName(
                            "com.codeforgelabs.docgrid.storage.LocalUploadStorage");
}
