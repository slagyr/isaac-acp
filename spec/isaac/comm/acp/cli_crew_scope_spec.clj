(ns isaac.comm.acp.cli-crew-scope-spec
  "A client started with -c X is scoped to crew X: every method that takes a
   sessionId refuses a session owned by another crew. Without -c, any session
   can be loaded and prompted (it runs as its own crew), as before."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.spec-helper :as session-helper]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.util.jsonrpc :as jrpc]
    [isaac.comm.acp.cli :as sut]
    [isaac.comm.acp.system :as system]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [speclj.core :refer :all])
  (:import
    (java.io BufferedReader StringReader StringWriter)))

(def ^:private scoped-opts
  {:crew             "main"
   :agents           {"main"  {:name "main" :soul "You are Isaac." :model "grover"}
                      "other" {:name "other" :soul "You are Other." :model "grover"}}
   :models           {"grover" {:alias "grover" :model "echo" :provider "grover" :context-window 32768}}
   :provider-configs {"grover" {:api "grover" :auth "none"}}})

(def ^:private root-config
  {:defaults  {:frequencies {:crew "main"}}
   :crew      {"main"  {:soul "You are Isaac." :model "grover"}
               "other" {:soul "You are Other." :model "grover"}}
   :models    {"grover" {:model "echo" :provider "grover"}}
   :providers {"grover" {}}})

(defn- lines [& messages] (str (str/join "\n" (map str/trim messages)) "\n"))
(defn- parse [out] (->> (str/split-lines (str out)) (remove str/blank?) (mapv #(json/parse-string % true))))

(defn- run-with-stdin [content opts]
  (binding [*in* (BufferedReader. (StringReader. content))]
    (let [out (StringWriter.) err (StringWriter.)
          exit (binding [*out* out *err* err] (sut/run opts))]
      {:exit exit :messages (parse out)})))

(defn- response [messages id] (first (filter #(= id (:id %)) messages)))
(defn- error-of [messages id] (get-in (response messages id) [:error]))
(defn- updates-for [messages sid]
  (filter #(and (= "session/update" (:method %)) (= sid (get-in % [:params :sessionId]))) messages))
(defn- prompt-line [id sid text]
  (jrpc/request-line id "session/prompt" {:sessionId sid :prompt [{:type "text" :text text}]}))
(defn- load-line [id sid] (jrpc/request-line id "session/load" {:sessionId sid}))
(defn- write-root-config! [root data]
  (let [path (str root "/config/isaac.edn") fs* (system/get :fs)]
    (fs/mkdirs fs* (fs/parent path))
    (fs/spit fs* path (pr-str data))))
(defn- fresh-dir [] (str "/test/acp-crew-" (random-uuid)))
(defn- refusals [] (filter #(= :acp/crew-refused (:event %)) @log/captured-logs))

(defn- seed! [dir]
  (session-helper/create-session! dir "zc-theirs" {:crew "other"})
  (session-helper/create-session! dir "zc-mine" {:crew "main"})
  (session-helper/append-message! dir "zc-theirs" {:role "user" :content "their secret plan"}))

(defn- should-refuse [messages id session-id]
  (should= {:code jrpc/INVALID_PARAMS :message (str "session not found: " session-id)}
           (error-of messages id)))

(describe "ACP CLI crew scope"

  #_{:clj-kondo/ignore [:invalid-arity]}
  (around [it]
    (system/with-system {:config (atom nil)}
      (session-helper/with-memory-store
        (do (grover/install-test-fixture!)
            (system/with-nested-system {:fs (fs/mem-fs)} (log/capture-logs (it)))))))

  (before (bridge-cancel/clear!))

  (it "-c main: session/load of another crew's session is refused and replays nothing"
    (let [dir (fresh-dir)]
      (seed! dir)
      (log/capture-logs
        (let [{:keys [messages]} (run-with-stdin (lines (load-line 1 "zc-theirs")) (assoc scoped-opts :state-dir dir))]
          (should-refuse messages 1 "zc-theirs")
          (should= [] (vec (updates-for messages "zc-theirs")))
          (should= :warn (:level (first (refusals))))
          (should= "session/load" (:method (first (refusals))))))))

  (it "-c main: session/prompt on another crew's session is refused before any turn runs"
    (let [dir (fresh-dir) calls (atom 0) chat grover/chat]
      (seed! dir)
      (with-redefs [grover/chat (fn [& args] (swap! calls inc) (apply chat args))]
        (log/capture-logs
          (let [{:keys [messages]} (run-with-stdin (lines (prompt-line 1 "zc-theirs" "hi")) (assoc scoped-opts :state-dir dir))]
            (should-refuse messages 1 "zc-theirs")
            (should= 0 @calls)
            (should= [] (vec (updates-for messages "zc-theirs")))
            (should= "session/prompt" (:method (first (refusals)))))))))

  (it "-c main -s <other crew's session>: the attaching session/new is refused"
    (let [dir (fresh-dir)]
      (seed! dir)
      (log/capture-logs
        (let [{:keys [messages]} (run-with-stdin (lines (jrpc/request-line 1 "session/new" {}))
                                                 (assoc scoped-opts :state-dir dir :session "zc-theirs"))]
          (should-refuse messages 1 "zc-theirs")
          (should= [] (vec (updates-for messages "zc-theirs")))
          (should= "session/new" (:method (first (refusals))))))))

  (it "leaves another crew's active turn alone for both cancel forms"
    (let [dir (fresh-dir)]
      (seed! dir)
      (let [sid "zc-theirs"
            cancel {:sessionId sid}
            turn (bridge-cancel/begin-turn! sid)]
        (try
          (log/capture-logs
            (let [{:keys [messages]} (run-with-stdin (lines (jrpc/request-line 7 "session/cancel" cancel)
                                                           (jrpc/notification-line "session/cancel" cancel)
                                                           (jrpc/request-line 8 "session/cancel" {:sessionId "absent"}))
                                                    (assoc scoped-opts :state-dir dir))]
              (should= [(jrpc/result 7 nil) (jrpc/result 8 nil)] messages)
              (should-not (bridge-cancel/cancelled? sid))
              (should= 2 (count (refusals)))))
          (finally (bridge-cancel/end-turn! sid turn))))))

  (it "refuses name aliases before loading, prompting or attaching"
    (let [dir (fresh-dir)
          alias "ZC Theirs"]
      (seed! dir)
      (let [{:keys [messages]} (run-with-stdin (lines (load-line 1 alias) (prompt-line 2 alias "hi")
                                                     (jrpc/request-line 3 "session/new" {:name alias}))
                                              (assoc scoped-opts :state-dir dir))]
        (doseq [id [1 2 3]] (should-refuse messages id alias))
        (should= [] (vec (updates-for messages "zc-theirs"))))))

  (it "refuses a cancel sent by a different crew using a session alias"
    (let [dir (fresh-dir)]
      (seed! dir)
      (log/capture-logs
        (let [{:keys [messages]} (run-with-stdin (jrpc/notification-line "session/cancel" {:sessionId "ZC Theirs"})
                                                (assoc scoped-opts :state-dir dir))]
          (should= [] messages)
          (should= [{:level :warn :method "session/cancel" :sessionId "ZC Theirs" :crew "other" :scope "main"}]
                   (mapv #(select-keys % [:level :method :sessionId :crew :scope]) (refusals)))))))

  (it "drops a refused prompt notification without reserving a turn"
    (let [dir (fresh-dir)
          expected (atom [])]
      (seed! dir)
      (with-redefs [bridge-cancel/expect-turn! #(swap! expected conj %)]
        (let [notice (jrpc/notification-line "session/prompt" {:sessionId "zc-theirs"
                                                               :prompt [{:type "text" :text "hi"}]})
              {:keys [messages]} (run-with-stdin notice (assoc scoped-opts :state-dir dir))]
          (should= [] messages)
          (should= [] @expected)))))

  (it "keeps reading after a scoped prompt with a non-string session id"
    (let [dir (fresh-dir)
          {:keys [messages exit]} (run-with-stdin (lines (prompt-line 1 42 "hello") (jrpc/request-line 2 "initialize"))
                                                 (assoc scoped-opts :state-dir dir))]
      (should= 0 exit)
      (should= {:code jrpc/INVALID_PARAMS :message "sessionId must be a string"} (error-of messages 1))
      (should= 1 (get-in (response messages 2) [:result :protocolVersion]))))

  (it "refuses an ownerless session before replaying it or running a turn"
    (let [dir (fresh-dir)
          sid "zc-legacy"]
      (session-helper/create-session! dir sid {:crew "other"})
      (store/update-session! session-helper/*session-store* sid {:crew nil})
      (let [{:keys [messages]} (run-with-stdin (lines (load-line 1 sid) (prompt-line 2 sid "hi"))
                                              (assoc scoped-opts :state-dir dir))]
        (should-refuse messages 1 sid)
        (should-refuse messages 2 sid)
        (should= [] (vec (updates-for messages sid)))
        (should-be-nil (:crew (session-helper/get-session dir sid))))))

  (it "gives the same prompt error for a session outside the scope and a missing session"
    (let [dir (fresh-dir)]
      (seed! dir)
      (let [{:keys [messages]} (run-with-stdin (lines (prompt-line 1 "zc-theirs" "hi")
                                                     (prompt-line 2 "zc-missing" "hi"))
                                              (assoc scoped-opts :state-dir dir))]
        (should-refuse messages 1 "zc-theirs")
        (should-refuse messages 2 "zc-missing")
        (should-be-nil (session-helper/get-session dir "zc-missing")))))

  (it "answers session/new for a missing scoped -s target just like an out-of-scope target"
    (let [dir (fresh-dir)
          {:keys [messages exit]} (run-with-stdin (jrpc/request-line 1 "session/new" {})
                                                 (assoc scoped-opts :state-dir dir :session "zc-missing"))]
      (should= 0 exit)
      (should-refuse messages 1 "zc-missing")))

  (it "-c main: the client's own crew still loads and prompts"
    (let [dir (fresh-dir)]
      (seed! dir)
      (log/capture-logs
        (let [{:keys [messages]} (run-with-stdin (lines (load-line 1 "zc-mine") (prompt-line 2 "zc-mine" "hello mine"))
                                                 (assoc scoped-opts :state-dir dir))]
          (should-be-nil (error-of messages 1))
          (should= "end_turn" (get-in (response messages 2) [:result :stopReason]))
          (should (seq (updates-for messages "zc-mine")))
          (should= [] (vec (refusals)))))))

  (it "without -c: another crew's session loads and prompts as its own crew (unchanged)"
    (let [dir (fresh-dir)]
      (write-root-config! dir root-config)
      (seed! dir)
      (log/capture-logs
        (let [{:keys [messages]} (run-with-stdin (lines (load-line 1 "zc-theirs") (prompt-line 2 "zc-theirs" "hello theirs"))
                                                 {:state-dir dir})]
          (should-be-nil (error-of messages 1))
          (should (some #(str/includes? (str %) "their secret plan") (updates-for messages "zc-theirs")))
          (should= "end_turn" (get-in (response messages 2) [:result :stopReason]))
          (should= [] (vec (refusals))))))))

(describe "unknown scoped crew"
  (around [it]
    (system/with-system {:config (atom nil)}
      (session-helper/with-memory-store
        (do (grover/install-test-fixture!)
            (system/with-nested-system {:fs (fs/mem-fs)} (log/capture-logs (it)))))))
  (it "refuses -c phantom before creating a named session"
    (let [dir (fresh-dir)
          {:keys [messages]} (run-with-stdin (lines (jrpc/request-line 1 "session/new" {:name "phantom-new"}))
                                             (assoc scoped-opts :crew "phantom" :state-dir dir))]
      (should= jrpc/INVALID_PARAMS (:code (error-of messages 1)))
      (should= "unknown crew: phantom" (:message (error-of messages 1)))
      (should-be-nil (session-helper/get-session dir "phantom-new")))))
