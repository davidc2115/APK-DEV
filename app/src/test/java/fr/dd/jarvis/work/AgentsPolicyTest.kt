package fr.dd.jarvis.work

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentsPolicyTest {
    @Test
    fun rangementGmailPeutFonctionnerSansAgentDeLectureDesNouveauxMails() {
        assertTrue(gmailOrganizerEnabled(agentRanger = true, only = null))
        assertTrue(gmailOrganizerEnabled(agentRanger = true, only = "mails"))
        assertFalse(gmailOrganizerEnabled(agentRanger = false, only = null))
        assertFalse(gmailOrganizerEnabled(agentRanger = true, only = "notifs"))
        // Agent courrier en pause : plus aucun tri automatique, même si la puce « Tri activé » est restée allumée.
        assertFalse(gmailOrganizerEnabled(agentRanger = true, only = null, agentMails = false))
    }
}
