package ai.ordinatio.sdk

import kotlinx.coroutines.flow.toList

/** A stand-in for the app's own token storage (the Android Keystore, a file, a server call). */
internal object MyTokenStore {
    suspend fun token(refresh: Boolean): String = if (refresh) "fresh-token" else "stored-token"
}

/** The code blocks of the README, compiled. The README test checks that each block there is the same text as its region here. */
internal object ReadmeExamples {
    suspend fun construct(): Pair<OrdinatioClient, OrdinatioClient> {
        // example: construct
        // A server or a script, with an organization API key (read from the environment, never from source):
        val client = OrdinatioClient(baseUrl = "https://www.cranberrycrm.com/api/v1", apiKey = System.getenv("CRANBERRY_KEY") ?: "crb_live_example")

        // An app that keeps a token (for example in the Android Keystore) and refreshes it:
        val appClient = OrdinatioClient(baseUrl = "https://www.cranberrycrm.com/api/v1", tokenProvider = { forceRefresh ->
            MyTokenStore.token(refresh = forceRefresh) // see "The token provider" below
        })
        // end example
        return client to appClient
    }

    suspend fun usage(client: OrdinatioClient) {
        // example: usage
        val people = client.getPeople(q = "ana", limit = 25)                 // PersonListResponse
        val created = client.postPeople(body = PersonCreate(email = "ana@example.com", stage = PersonCreateStage.LEAD))
        val one = client.getPeopleById(id = "p1")                            // PersonResponse: one.data.email

        // Change a record: Field.Absent keeps the value, Field.Null clears it, Field.Value sets it.
        client.patchPeopleById(id = "p1", body = PersonUpdate(name = Field.Value("Ana Lee"), phone = Field.Null))
        // end example
        check(people.data.size >= 0 && created.id.isNotEmpty() && one.data.email.isNotEmpty())
    }

    suspend fun paging(client: OrdinatioClient): List<Person> {
        // example: paging
        // Every row of a list, page after page. Cancelling the collecting coroutine ends the walk.
        val everyone: List<Person> = client.getPeopleItems(q = "ana").toList()

        // The full answers, one page at a time:
        val pages: List<PersonListResponse> = client.getPeoplePages(limit = 50).toList()
        // end example
        check(pages.size >= 0)
        return everyone
    }

    suspend fun errors(client: OrdinatioClient): String {
        // example: errors
        try {
            client.postEmailsByIdReply(id = "e1", body = EmailReply(body = "Thanks!"))
        } catch (e: OrdinatioApiException) {
            when {
                e.outcomeUnknown -> return "the mail may already be sent: look at the mailbox, do not send it again"
                e.isRetryable -> return "try again later"
                else -> return "refused: ${e.code.rawValue}"
            }
        } catch (e: OrdinatioNetworkException) {
            return if (e.outcomeUnknown) "no answer: the mail may already be sent" else "no answer"
        } catch (e: OrdinatioDecodingException) {
            // The server answered with success, but the answer cannot be read: the mail may have been sent.
            return if (e.outcomeUnknown) "the answer could not be read: the mail may have been sent" else "the answer could not be read"
        } catch (e: OrdinatioAbortException) {
            // Cancelled: the request may already have reached the server.
            if (e.outcomeUnknown) return "cancelled: the mail may already be sent"
            throw e
        }
        // end example
        return "sent"
    }

    suspend fun options(client: OrdinatioClient) {
        // example: options
        // One call with its own timeout, its own retry numbers and an idempotency key of its own:
        client.postPeople(
            body = PersonCreate(email = "bo@example.com"),
            options = CallOptions(timeoutMs = 10_000, idempotencyKey = "signup-4711", retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 2))),
        )
        // end example
    }
}
