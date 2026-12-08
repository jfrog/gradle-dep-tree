package com.jfrog.tasks;

import com.jfrog.GradleDepTreeResults;
import com.jfrog.GradleDependencyNode;
import com.jfrog.Utils;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.internal.project.ProjectState;
import org.gradle.api.tasks.*;
import org.gradle.internal.build.BuildStateRegistry;
import org.gradle.internal.build.IncludedBuildState;

import javax.annotation.Nonnull;
import javax.inject.Inject;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import static com.jfrog.GradleDependencyTreeUtils.addConfiguration;
import static com.jfrog.GradleDependencyTreeUtils.finalizeUnknownTypes;

/**
 * Represents the generateDepTrees Gradle task.
 * <p>
 * The task is intentionally NOT cacheable. It writes the summary file ({@link #OUTPUT_FILE_PROPERTY}) from inside the
 * task action, and the summary contains absolute paths, so it can't be restored from the build cache - a cache hit would
 * skip the action and leave the summary file unwritten. In addition, the result depends on data that isn't declared as
 * inputs (settings, version catalogs, dynamic versions, system properties), so a cached result could be stale.
 * The task is never considered up-to-date while the summary file is missing, so it re-runs if the file is deleted or
 * its path changes.
 *
 * @author yahavi
 **/
public class GenerateDepTrees extends DefaultTask {
    public static final String OUTPUT_FILE_PROPERTY = "com.jfrog.depsTreeOutputFile";
    public static final String TASK_NAME = "generateDepTrees";
    public static final String INCLUDE_ALL_BUILD_FILES = "com.jfrog.includeAllBuildFiles";
    public static final String CURATION_AUDIT_MODE = "com.jfrog.curationAuditMode";
    public static final String INCLUDE_INCLUDED_BUILDS = "com.jfrog.includeIncludedBuilds";
    public static final String EXCLUDE_CONFIGURATIONS_PATTERN = "com.jfrog.excludeConfigurationsPattern";

    private final Path pluginOutputDir = Paths.get(getProject().getRootProject().getBuildDir().getPath(), "gradle-dep-tree");
    private final boolean includeAllBuildFiles;
    private final boolean includeIncludedBuilds;
    private final String excludeConfigurationsPattern;

    public GenerateDepTrees() {
        includeAllBuildFiles = Boolean.parseBoolean(System.getProperty(INCLUDE_ALL_BUILD_FILES, "false"));
        includeIncludedBuilds = Boolean.parseBoolean(System.getProperty(INCLUDE_INCLUDED_BUILDS, "false"));
        String patternProp = System.getProperty(EXCLUDE_CONFIGURATIONS_PATTERN);
        excludeConfigurationsPattern = patternProp == null ? "" : patternProp.trim();
        // When scanning all build files from the root task, subproject task instances are redundant
        // and would race on the summary file if they also wrote it.
        setImpliesSubProjects(!includeAllBuildFiles);
        // The summary file is written by the task action and is not a declared output (declaring it on several tasks of
        // the same build would make them share an output). Make sure the action runs if the summary file is missing.
        getOutputs().upToDateWhen(element -> !writesSummary() || summaryFileExists());
        setOnlyIf(element -> {
            if (System.getProperty(OUTPUT_FILE_PROPERTY) == null) {
                throw new GradleException("'" + OUTPUT_FILE_PROPERTY + "' system property is mandatory");
            }
            return true;
        });

        // On Gradle 7.4+, mark this task as incompatible with the configuration cache
        List<Integer> gradleVersionParts = Arrays.stream(getProject().getGradle().getGradleVersion().split("\\."))
                .map(Integer::valueOf)
                .collect(Collectors.toList());
        if (gradleVersionParts.get(0) >= 8 || (gradleVersionParts.get(0) == 7 && gradleVersionParts.get(1) >= 4)) {
            notCompatibleWithConfigurationCache("Accesses projects at execution time");
        }
    }

    @Inject
    public BuildStateRegistry getBuildStateRegistry() {
        throw new UnsupportedOperationException();
    }

    @Internal
    @Override
    @Nonnull
    public String getName() {
        return TASK_NAME;
    }

    /**
     * This method is used by Gradle, to decide whether this task is up-to-date or should be running.
     * If the build.gradle of the project or a build.gradle file of a parent project was changed, the cache should be invalidated.
     *
     * @return a list of the build.gradle files of the project and its parents.
     */
    @InputFiles
    @Classpath
    public List<File> getInputFile() {
        List<File> inputFiles = new ArrayList<>();
        for (Project project = getProject(); project != null; project = project.getParent()) {
            inputFiles.add(project.getBuildFile());
        }
        return inputFiles;
    }

    /**
     * This method is used by Gradle, to decide whether this task is up-to-date or should be running.
     * If an output file is missing, the task will be executed.
     *
     * @return a list of the output files of the task.
     */
    @OutputFiles
    public List<File> getOutputFiles() {
        List<File> outputFiles = new ArrayList<>();
        for (Project project : getRelatedProjects()) {
            outputFiles.add(getProjectOutputFile(project));
        }
        return outputFiles;
    }

    /**
     * Regex used to skip matching Gradle configuration names when building the dependency tree.
     * Empty means no configurations are excluded. Controlled by {@link #EXCLUDE_CONFIGURATIONS_PATTERN}.
     */
    @Input
    public String getExcludeConfigurationsPattern() {
        return excludeConfigurationsPattern;
    }

    @TaskAction
    void generateDepTrees() throws IOException {
        createOutputDir();
        for (Project project : getRelatedProjects()) {
            GradleDepTreeResults results = createProjectDependencyTree(project);
            // Write output to file
            Utils.saveToFileAsJson(getProjectOutputFile(project), results);
        }
        if (writesSummary()) {
            writeDepTreeSummary();
        }
    }

    /**
     * Only one task instance writes the summary file: the root project's task, or every task when it runs from the
     * subproject context ({@code includeAllBuildFiles=false}).
     */
    private boolean writesSummary() {
        return getProject() == getProject().getRootProject() || !includeAllBuildFiles;
    }

    private boolean summaryFileExists() {
        String outputFilePath = System.getProperty(OUTPUT_FILE_PROPERTY);
        return outputFilePath == null || new File(outputFilePath).getAbsoluteFile().exists();
    }

    private void writeDepTreeSummary() {
        String outputFilePath = System.getProperty(OUTPUT_FILE_PROPERTY);
        if (outputFilePath == null) {
            return;
        }
        List<File> writtenFiles = listExistingOutputFiles();
        if (writtenFiles.isEmpty()) {
            throw new GradleException("generateDepTrees produced no output files under " + pluginOutputDir);
        }
        File summaryFile = resolveSummaryOutputFile(outputFilePath);
        try (BufferedWriter writer = Files.newBufferedWriter(summaryFile.toPath(), StandardCharsets.UTF_8)) {
            for (File file : writtenFiles) {
                writer.append(file.getAbsolutePath()).append(System.lineSeparator());
            }
            writer.flush();
        } catch (IOException e) {
            throw new GradleException("File '" + summaryFile + "' is not writable", e);
        }
    }

    /**
     * Resolve and validate the user-provided summary output path from the JVM system property.
     * Canonicalizes the path to prevent traversal via {@code ..} or symbolic links.
     */
    private File resolveSummaryOutputFile(String outputFilePath) {
        if (outputFilePath.indexOf('\0') >= 0) {
            throw new GradleException("Invalid output file path: " + outputFilePath);
        }
        try {
            File summaryFile = new File(outputFilePath).getCanonicalFile();
            File parent = summaryFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                throw new GradleException("Cannot create parent directory for output file: " + outputFilePath);
            }
            return summaryFile;
        } catch (IOException e) {
            throw new GradleException("Invalid output file path: " + outputFilePath, e);
        }
    }

    private List<File> listExistingOutputFiles() {
        List<File> writtenFiles = new ArrayList<>();
        File outputDir = pluginOutputDir.toFile();
        if (!outputDir.isDirectory()) {
            return writtenFiles;
        }
        Path outputDirPath;
        try {
            outputDirPath = outputDir.getCanonicalFile().toPath();
        } catch (IOException e) {
            throw new GradleException("Failed to resolve dependency tree output directory: " + pluginOutputDir, e);
        }
        File[] files = outputDir.listFiles();
        if (files == null) {
            return writtenFiles;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            try {
                if (file.getCanonicalFile().toPath().startsWith(outputDirPath)) {
                    writtenFiles.add(file);
                }
            } catch (IOException e) {
                throw new GradleException("Failed to resolve dependency tree output file: " + file, e);
            }
        }
        return writtenFiles;
    }

    /**
     * Related projects:
     * - The current running project.
     * - Subprojects that don't contain build.gradle file - this is needed to allow running this task concurrently on
     * build.gradle files. The user should be allowed to run "gradle generateDepTrees" on each one of the
     * build.gradle files in his/her project.
     *
     * @return list of related projects.
     */
    private List<Project> getRelatedProjects() {
        Map<String, Project> projectsMap = new HashMap<>();
        Project rootProj = getProject();

        projectsMap.put(rootProj.getPath(), rootProj);

        for (Project project : rootProj.getSubprojects()) {
            if (includeAllBuildFiles || !project.getBuildFile().exists()) {
                projectsMap.put(project.getPath(), project);
            }
        }

        if (includeIncludedBuilds) {
            try {
                for (IncludedBuildState b : getBuildStateRegistry().getIncludedBuilds()) {
                    for (ProjectState ps : b.getProjects().getAllProjects()) {
                        for (Project p : ps.getMutableModel().getAllprojects()) {
                            projectsMap.put(p.getPath(), p);
                        }
                    }
                }
            } catch (Exception e) {
                // Don't fail the entire process
                e.printStackTrace(System.err);
            }

        }

        return new ArrayList<>(projectsMap.values());
    }

    /**
     * Get the output file of the project. The output files are list of files under ${buildDir}/gradle-dep-tree
     * directory. The files are generated in the end of the "generateDepTrees" task, for each one of the related
     * projects. To support special characters, the name of the output file is a base64 encoding of the project name.
     *
     * @param project - The current Gradle project
     * @return the output file of the project.
     */
    private File getProjectOutputFile(Project project) {
        return project.file(pluginOutputDir.resolve(Base64.getEncoder().encodeToString(project.getName().getBytes(StandardCharsets.UTF_8))));
    }

    /**
     * Create "${buildDir}/gradle-dep-tree" directory.
     *
     * @throws IOException in case of any I/O error.
     */
    private void createOutputDir() throws IOException {
        Files.createDirectories(pluginOutputDir);
    }

    /**
     * Generate the dependency tree for all project's configurations.
     *
     * @param project - The Gradle project
     * @return a result object containing the root of the tree, the nodes and the relations between them.
     */
    private GradleDepTreeResults createProjectDependencyTree(Project project) {
        String rootId = getProjectModuleId(project);
        GradleDependencyNode root = new GradleDependencyNode();
        Map<String, GradleDependencyNode> nodes = new HashMap<>();
        nodes.put(rootId, root);

        // To prevent ConcurrentModificationException, we clone the configuration names before iterating over them.
        // This avoids issues caused by dynamic modifications by other Gradle plugins.
        ConfigurationContainer configsContainer = project.getConfigurations();
        Set<String> names = new HashSet<>(configsContainer.getNames());
        Pattern excludePattern = compileExcludePattern(excludeConfigurationsPattern);
        Set<String> fallbackEligibleIds = new HashSet<>();
        for (String name : names) {
            if (excludePattern != null && name != null && excludePattern.matcher(name).find()) {
                continue;
            }
            // Pass `project` so synthesizeProjectNodeId can resolve sibling subprojects
            // (keeps synthesized ids aligned with getProjectModuleId).
            addConfiguration(project, root, configsContainer.getByName(name), nodes, fallbackEligibleIds);
        }
        finalizeUnknownTypes(nodes, fallbackEligibleIds);
        return new GradleDepTreeResults(rootId, nodes);
    }

    /**
     * Returns true when {@code configurationName} should be skipped for the given exclude regex.
     * Blank/null {@code pattern} never excludes. Invalid patterns throw {@link IllegalArgumentException}.
     */
    public static boolean shouldExcludeConfiguration(String configurationName, String pattern) {
        if (pattern == null || pattern.trim().isEmpty()) {
            return false;
        }
        if (configurationName == null) {
            return false;
        }
        try {
            return Pattern.compile(pattern).matcher(configurationName).find();
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid " + EXCLUDE_CONFIGURATIONS_PATTERN + ": " + pattern, e);
        }
    }

    private static Pattern compileExcludePattern(String pattern) {
        if (pattern == null || pattern.trim().isEmpty()) {
            return null;
        }
        try {
            return Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new GradleException("Invalid " + EXCLUDE_CONFIGURATIONS_PATTERN + ": " + pattern, e);
        }
    }

    private String getProjectModuleId(Project project) {
        return Utils.buildModuleId(
                project.getGroup().toString(),
                project.getName(),
                project.getVersion().toString());
    }
}
