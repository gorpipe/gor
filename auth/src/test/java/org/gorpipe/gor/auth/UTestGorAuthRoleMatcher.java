package org.gorpipe.gor.auth;

import org.junit.Assert;
import org.junit.Test;

import java.util.*;

import static org.gorpipe.gor.auth.GorAuthRoleMatcher.SYSTEM_ADMIN_ROLE;

public class UTestGorAuthRoleMatcher {


    @Test
    public void testGetRolesThatGiveAccess() {
        //static List<String> getRolesThatGiveAccess(String project, String subject, AuthorizationAction... actions) {

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", null, AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "", AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:file:write:s1", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "s1", AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:file:write:s1/*", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "s1/*", AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:file:write:folder1/file1", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "folder1/file1", AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("", null, AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("", "s1", AuthorizationAction.WRITE));

        Assert.assertEquals(Arrays.asList("prj:p1:file:write", "prj:p1:file:write:user_data/user1/file1", "prj:p1:file:write:user_data", "prj:p1:project_admin", "system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE));


    }

    @Test
    public void testMatchRolePatterns() {
        //static boolean matchRolePatterns(List<String> userRolesPatterns, List<String> allowAccessRoles) {

        // Allow

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:file:write"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:file:write:*"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:file:write:user_data/*"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));


        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:project_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));


        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:project_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "root/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "root/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("system_admin"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "/root/file1", AuthorizationAction.WRITE)));

        // Deny


        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList(""),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("some_other_folder"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("some_other_folder/*"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("user_data/user2/*"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("user_data/user1/file2"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(false, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("user_data/user1/file2"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));


        // User data special

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:file:write:user_data"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE)));

        Assert.assertEquals(true, GorAuthRoleMatcher.matchRolePatterns(Arrays.asList("prj:p1:file:write:user_data"),
                GorAuthRoleMatcher.getRolesThatGiveAccess("p1", "user_data/user1/file1", AuthorizationAction.WRITE_TO_USER_DATA)));


    }

    @Test
    public void testSystemAdminAcccess() {
        GorAuthInfo authInfo = new GeneralAuthInfo("p1", "u1", Arrays.asList("role1", SYSTEM_ADMIN_ROLE, "rol2"));
        Assert.assertEquals(true, GorAuthRoleMatcher.hasRolebasedSystemAdminAccess(authInfo));
    }

    @Test
    public void testWithEnvironmentScopedRoles() {
        Assert.assertEquals(Arrays.asList("prj:p1:query", "system_admin", "env:clinops-stg:prj:p1:query"),
                GorAuthRoleMatcher.withEnvironmentScopedRoles(Arrays.asList("prj:p1:query", "system_admin"), "clinops-stg"));

        // Unknown environment: only roles for all environments (env:*) count.
        Assert.assertEquals(Arrays.asList("prj:p1:query", "system_admin", "env:*:prj:p1:query"),
                GorAuthRoleMatcher.withEnvironmentScopedRoles(Arrays.asList("prj:p1:query", "system_admin"), null));
        Assert.assertEquals(Arrays.asList("prj:p1:query", "env:*:prj:p1:query"),
                GorAuthRoleMatcher.withEnvironmentScopedRoles(Arrays.asList("prj:p1:query"), " "));
    }

    private static boolean hasQueryAccess(String environment, String... userRoles) {
        return GorAuthRoleMatcher.hasRolebasedAccess(environment, Arrays.asList(userRoles), "p1", null,
                AuthorizationAction.QUERY.value);
    }

    @Test
    public void testEnvironmentScopedRoleInMatchingEnvironment() {
        Assert.assertTrue(hasQueryAccess("clinops-stg", "env:clinops-stg:prj:p1:query"));
        Assert.assertTrue(hasQueryAccess("clinops-stg", "env:clinops-stg:prj:*:query"));
        Assert.assertTrue(hasQueryAccess("clinops-stg", "env:clinops-stg:prj:p1:project_admin"));
        Assert.assertTrue(hasQueryAccess("clinops-stg", "env:clinops-*:prj:p1:query"));
        Assert.assertTrue(hasQueryAccess("clinops-stg", "r\"env:clinops-(dev|stg):prj:p1:query\""));
    }

    @Test
    public void testEnvironmentScopedRoleInOtherEnvironmentIsDenied() {
        Assert.assertFalse(hasQueryAccess("clinops-stg", "env:clinops-prd:prj:p1:query"));
        Assert.assertFalse(hasQueryAccess("clinops-stg", "env:clinops-fda-stg:prj:p1:query"));
        Assert.assertFalse(hasQueryAccess("clinops-stg", "env:clinops-prd:prj:*:project_admin"));
        Assert.assertFalse(hasQueryAccess("clinops-prd", "r\"env:clinops-(dev|stg):prj:p1:query\""));
        // Right environment, other project.
        Assert.assertFalse(hasQueryAccess("clinops-stg", "env:clinops-stg:prj:p2:query"));
    }

    @Test
    public void testRolesForAllEnvironments() {
        // No environment and env:* both mean every environment.
        Assert.assertTrue(hasQueryAccess("clinops-prd", "prj:p1:query"));
        Assert.assertTrue(hasQueryAccess("clinops-prd", "prj:*:query"));
        Assert.assertTrue(hasQueryAccess("clinops-prd", "env:*:prj:p1:query"));
        Assert.assertTrue(hasQueryAccess("clinops-prd", "env:*:prj:*:query"));
    }

    @Test
    public void testUnknownEnvironmentDeniesEnvironmentScopedRoles() {
        Assert.assertTrue(hasQueryAccess(null, "prj:p1:query"));
        Assert.assertTrue(hasQueryAccess(null, "env:*:prj:p1:query"));
        Assert.assertTrue(hasQueryAccess("", "env:*:prj:p1:query"));
        Assert.assertFalse(hasQueryAccess(null, "env:clinops-stg:prj:p1:query"));
        Assert.assertFalse(hasQueryAccess("", "env:clinops-stg:prj:p1:query"));
    }

    @Test
    public void testSystemAdminIsNotEnvironmentScoped() {
        Assert.assertTrue(hasQueryAccess("clinops-stg", SYSTEM_ADMIN_ROLE));
        Assert.assertFalse(hasQueryAccess("clinops-stg", "env:clinops-stg:" + SYSTEM_ADMIN_ROLE));
    }

    @Test
    public void testEnvironmentScopedRoleWithAuthInfo() {
        // Exec policy (gdb-gor-services) and file access use these entry points.
        Assert.assertFalse(GorAuthRoleMatcher.hasRolebasedAccess("clinops-stg",
                List.of("env:clinops-prd:prj:p1:exec:calc:run"), "p1", null, "exec:calc:run"));
        Assert.assertTrue(GorAuthRoleMatcher.hasRolebasedAccess("clinops-stg",
                List.of("env:clinops-stg:prj:p1:exec:calc:run"), "p1", null, "exec:calc:run"));
        Assert.assertTrue(GorAuthRoleMatcher.hasRolebasedAccess("clinops-stg",
                List.of("env:clinops-stg:prj:p1:file:write:user_data"), "p1", "user_data/u1/f1",
                AuthorizationAction.WRITE.value));
    }

    @Test
    public void testNoProjectGivesNoUserDataAccess() {
        for (String project : new String[]{null, ""}) {
            Assert.assertEquals(List.of(SYSTEM_ADMIN_ROLE),
                    GorAuthRoleMatcher.getRolesThatGiveAccess(project, "user_data/u1/f1", AuthorizationAction.WRITE));
            for (String role : List.of("prj:*:file:write:user_data", "env:*:prj:*:file:write:user_data",
                    "env:clinops-stg:prj:*:file:write:user_data")) {
                Assert.assertFalse(role, GorAuthRoleMatcher.hasRolebasedAccess("clinops-stg", List.of(role), project,
                        "user_data/u1/f1", AuthorizationAction.WRITE.value));
            }
        }
    }

    @Test
    public void testReadEnvironment() {
        String key = GorAuthRoleMatcher.ENVIRONMENT_NAME_KEY;
        String old = System.getProperty(key);
        try {
            System.setProperty(key, " clinops-stg ");
            Assert.assertEquals("clinops-stg", GorAuthRoleMatcher.readEnvironment());
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
    }


}
