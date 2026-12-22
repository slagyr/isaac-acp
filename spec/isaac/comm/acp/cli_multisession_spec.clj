(ns isaac.comm.acp.cli-multisession-spec
  "One `isaac acp` process serving many sessions: session/new with distinct
   names, session/load of existing sessions (each replayed under its own
   sessionId), and prompts that land in their own transcript."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.spec-helper :as session-helper]
    [isaac.agent.util.jsonrpc :as jrpc]
    [isaac.comm.acp.cli :as sut]
    [isaac.comm.acp.system :as system]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [speclj.core :refer :all])
  (:import
    (java.io BufferedReader StringReader StringWriter)))

(def ^:private base-opts
  {:crew             "main"
   :agents           {"main" {:name "main" :soul "You are Isaac." :model "grover"}}
   :models           {"grover" {:alias "grover" :model "echo" :provider "grover" :context-window 32768}}
   :provider-configs {"grover" {:api "grover" :auth "none"}}})

(defn- lines [& messages] (str (str/join "\n" messages) "\n"))

(defn- run-with-stdin [content opts]
  (binding [*in* (BufferedReader. (StringReader. content))]
    (let [out (StringWriter.) err (StringWriter.)
          exit (binding [*out* out *err* err] (sut/run opts))]
      {:exit     exit
       :messages (->> (str/split-lines (str out)) (remove str/blank?) (mapv #(json/parse-string % true)))})))

(defn- response [messages id] (first (filter #(= id (:id %)) messages)))
(defn- session-id-of [messages id] (get-in (response messages id) [:result :sessionId]))
(defn- replayed [messages sid]
  (->> messages
       (filter #(and (= "session/update" (:method %)) (= sid (get-in % [:params :sessionId]))))
       (keep #(get-in % [:params :update :content :text]))))
(defn- prompt-line [id sid text]
  (jrpc/request-line id "session/prompt" {:sessionId sid :prompt [{:type "text" :text text}]}))
(defn- write-root-config! [root data]
  (let [path (str root "/config/isaac.edn") fs* (system/get :fs)]
    (fs/mkdirs fs* (fs/parent path))
    (fs/spit fs* path (pr-str data))))
(defn- fresh-dir [] (str "/test/acp-multi-" (random-uuid)))

(describe "ACP CLI: one process, many sessions"

  #_{:clj-kondo/ignore [:invalid-arity]}
  (around [it]
    (system/with-system {:config (atom nil)}
      (session-helper/with-memory-store
        (do (grover/install-test-fixture!)
            (system/with-nested-system {:fs (fs/mem-fs)} (log/capture-logs (it)))))))

  (it "loads two existing sessions, each replayed under its own sessionId"
    (let [dir (fresh-dir)]
      (doseq [[sid said] [["zc-a" "alpha"] ["zc-b" "bravo"]]]
        (session-helper/create-session! dir sid)
        (session-helper/append-message! dir sid {:role "user" :content said})
        (session-helper/append-message! dir sid {:role "assistant" :content (str said " reply")}))
      (let [{:keys [messages exit]}
            (run-with-stdin (lines (jrpc/request-line 1 "session/load" {:sessionId "zc-a"})
                                   (jrpc/request-line 2 "session/load" {:sessionId "zc-b"}))
                            (assoc base-opts :state-dir dir))]
        (should= 0 exit)
        (should= ["alpha" "alpha reply"] (replayed messages "zc-a"))
        (should= ["bravo" "bravo reply"] (replayed messages "zc-b"))
        (should (contains? (response messages 1) :result))
        (should (contains? (response messages 2) :result)))))

  (it "still attaches the --session target when session/new names it"
    (let [dir (fresh-dir)]
      (session-helper/create-session! dir "zc-pinned" {:crew "main"})
      (let [{:keys [messages]} (run-with-stdin (lines (jrpc/request-line 1 "session/new" {:name "zc-pinned"}))
                                               (assoc base-opts :state-dir dir :session "zc-pinned"))]
        (should= "zc-pinned" (session-id-of messages 1)))))

  (it "keeps reusing the resolver session for unnamed session/new"
    (let [dir (fresh-dir)
          {:keys [messages]} (run-with-stdin (lines (jrpc/request-line 1 "session/new" {})
                                                    (jrpc/request-line 2 "session/new" {}))
                                             (assoc base-opts :state-dir dir))]
      (should= (session-id-of messages 1) (session-id-of messages 2))))

  (it "runs prompts for two sessions on one connection into their own transcripts"
    (let [dir (fresh-dir)
          _   (write-root-config! dir {:defaults  {:frequencies {:crew "main"}}
                                       :crew      {"main" {:soul "You are Isaac." :model "grover"}}
                                       :models    {"grover" {:model "echo" :provider "grover"}}
                                       :providers {"grover" {}}})
          _ (doseq [sid ["zc-p1" "zc-p2"]] (session-helper/create-session! dir sid {:crew "main"}))
          {:keys [messages exit]}
          (run-with-stdin (lines (prompt-line 3 "zc-p1" "first chat")
                                 (prompt-line 4 "zc-p2" "second chat"))
                          {:state-dir dir :crew "main"})
          users (fn [sid] (->> (session-helper/get-transcript dir sid)
                               (keep :message) (filter #(= "user" (:role %)))
                               (map #(str (:content %)))))]
      (should= 0 exit)
      (should= "end_turn" (get-in (response messages 3) [:result :stopReason]))
      (should= "end_turn" (get-in (response messages 4) [:result :stopReason]))
      (should (some #(str/includes? % "first chat") (users "zc-p1")))
      (should-not (some #(str/includes? % "second chat") (users "zc-p1")))
      (should (some #(str/includes? % "second chat") (users "zc-p2"))))))
