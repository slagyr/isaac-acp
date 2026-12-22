Feature: ACP crew scope
  `isaac acp -c <crew>` scopes the client to one crew. Another crew's
  session looks the same as a missing one. Without -c the client is
  unscoped.

  Background:
    Given default Grover setup
    And the ACP commands are registered
    And the isaac EDN file "config/crew/cordelia.edn" exists with:
      | path  | value            |
      | model | echo             |
      | soul  | You are Cordelia |
    And the isaac EDN file "config/crew/ketch.edn" exists with:
      | path  | value             |
      | model | echo              |
      | soul  | You are a pirate. |
    And the following sessions exist:
      | name    | crew     |
      | harbor  | cordelia |
      | mooring | ketch    |
    And session "harbor" has transcript:
      | type    | message.role | message.content |
      | message | user         | tide tables     |

  @wip
  Scenario: a scoped client cannot load another crew's session
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/load","params":{"sessionId":"harbor"}}
      """
    When isaac is run with "acp -c ketch"
    Then the stdout has a JSON-RPC response for id 1:
      | key           | value                      |
      | error.code    | -32602                     |
      | error.message | #"session not found: harbor" |
    And the stdout does not contain "tide tables"
    And the stdout does not contain "cordelia"
    And the log has entries matching:
      | level | event             | method       | sessionId | crew     | scope |
      | :warn | :acp/crew-refused | session/load | harbor    | cordelia | ketch |

  @wip
  Scenario: a scoped client cannot prompt another crew's session
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/prompt","params":{"sessionId":"harbor","prompt":[{"type":"text","text":"avast"}]}}
      """
    When isaac is run with "acp -c ketch"
    Then the stdout has a JSON-RPC response for id 1:
      | key           | value                        |
      | error.code    | -32602                       |
      | error.message | #"session not found: harbor" |
    And session "harbor" has transcript not matching:
      | type    | message.role | message.content |
      | message | user         | avast           |

  @wip
  Scenario: a refused cancel request answers like a cancel of a missing session
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/cancel","params":{"sessionId":"harbor"}}
      """
    When isaac is run with "acp -c ketch"
    Then the stdout has a JSON-RPC response for id 1:
      | key    | value |
      | result |       |
    And the log has entries matching:
      | level | event             | method         | sessionId |
      | :warn | :acp/crew-refused | session/cancel | harbor    |

  @wip
  Scenario: a refused cancel notification gets no response
    Given stdin is:
      """
      {"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId":"harbor"}}
      """
    When isaac is run with "acp -c ketch"
    Then the stdout does not contain "jsonrpc"
    And the log has entries matching:
      | level | event             | method         | sessionId |
      | :warn | :acp/crew-refused | session/cancel | harbor    |

  @wip
  Scenario: a scoped client cannot attach to another crew's session with -s
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/new","params":{}}
      """
    When isaac is run with "acp -c ketch -s harbor"
    Then the stdout has a JSON-RPC response for id 1:
      | key           | value                        |
      | error.code    | -32602                       |
      | error.message | #"session not found: harbor" |
    And the stdout does not contain "tide tables"

  @wip
  Scenario: an unknown crew cannot create a session
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/new","params":{"name":"ghost-ship"}}
      """
    When isaac is run with "acp -c davyjones"
    Then the stdout has a JSON-RPC response for id 1:
      | key           | value                      |
      | error.code    | -32602                     |
      | error.message | #"unknown crew: davyjones" |
    And the session count is 2

  @wip
  Scenario: --with-crew cannot widen the scope
    Given stdin is empty
    When isaac is run with "acp -c ketch --with-crew cordelia"
    Then the stderr contains "--with-crew cordelia conflicts with -c ketch"
    And the exit code is 1

  @wip
  Scenario: an unscoped client can load any crew's session
    Given stdin is:
      """
      {"jsonrpc":"2.0","id":1,"method":"session/load","params":{"sessionId":"harbor"}}
      """
    When isaac is run with "acp"
    Then the stdout contains "tide tables"
    And the log has no entries matching:
      | event             |
      | :acp/crew-refused |
